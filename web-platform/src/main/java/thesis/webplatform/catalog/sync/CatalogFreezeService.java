package thesis.webplatform.catalog.sync;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogSourceReader;
import thesis.webplatform.pricing.VndPricing;
import thesis.webplatform.media.MediaStorage;
import thesis.webplatform.media.MediaException;

@Service
public class CatalogFreezeService {
    public static final int MAX_BODY=2*1024*1024,MAX_PRODUCT=256*1024,MAX_TOTAL=256*1024*1024;
    public record Receipt(String generationId,String jobId,String manifestSha256,long productCount,int chunks,int taxonomyCount,long byteCount,String outcome){}
    private record Category(long id,String publicId,Long parent,String name,String path){}
    private record Chunk(int number,byte[] body,int count){}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final ObjectProvider<MediaStorage> storage;
    private record Asset(long id,String publicId,String key,String type,int size,String hash,String state){}
    public CatalogFreezeService(JdbcTemplate jdbc,ObjectMapper json,Clock clock,PlatformTransactionManager transactions,ObjectProvider<MediaStorage> storage){
        this.jdbc=jdbc;this.json=json;this.clock=clock;this.transaction=new TransactionTemplate(transactions);this.storage=storage;
    }

    public Receipt freeze(String publicId){
        uuid(publicId);
        var checked=new HashMap<Long,Asset>();
        // File IO stays outside the publication transaction. Recheck immutable metadata under lock below.
        if(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_manifests m JOIN catalog_generations g ON g.id=m.generation_id WHERE g.public_id=?",Long.class,publicId)==0){
            var assets=jdbc.query("SELECT DISTINCT a.id,a.public_id,a.storage_key,a.content_type,a.byte_size,a.sha256,a.state FROM catalog_generations g JOIN generation_products gp ON gp.generation_id=g.id JOIN product_media pm ON pm.revision_id=gp.revision_id JOIN media_assets a ON a.id=pm.asset_id WHERE g.public_id=?",
                    (r,n)->new Asset(r.getLong(1),r.getString(2),r.getString(3),r.getString(4),r.getInt(5),r.getString(6),r.getString(7)),publicId);
            if(!assets.isEmpty()){
                if(TransactionSynchronizationManager.isActualTransactionActive())throw new CatalogSyncException("SYNC_MEDIA_PREFLIGHT_TRANSACTION");
                var files=storage.getIfAvailable();if(files==null)throw new CatalogSyncException("SYNC_MEDIA_NOT_READY");
                for(var asset:assets){
                    if(!Set.of("STAGED","AVAILABLE").contains(asset.state())||!Set.of("image/jpeg","image/png").contains(asset.type())||!CatalogMediaUrl.valid("/media/"+asset.publicId()))throw new CatalogSyncException("SYNC_MEDIA_NOT_READY");
                    try{files.read(asset.key(),asset.size(),asset.hash());}catch(MediaException e){throw new CatalogSyncException("SYNC_MEDIA_INTEGRITY_FAILED");}
                    checked.put(asset.id(),asset);
                }
            }
        }
        return transaction.execute(status->freezeSnapshot(publicId,checked));
    }
    private Receipt freezeSnapshot(String publicId,Map<Long,Asset> checked){
        var publication=jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1 FOR UPDATE");
        var generations=jdbc.queryForList("SELECT g.*,p.public_id parent_public_id FROM catalog_generations g LEFT JOIN catalog_generations p ON p.id=g.parent_id WHERE g.public_id=? FOR UPDATE",publicId);
        if(generations.size()!=1)throw new CatalogSyncException("SYNC_GENERATION_NOT_FOUND");
        var g=generations.get(0);long id=((Number)g.get("id")).longValue();
        var existing=jdbc.queryForList("SELECT m.*,j.public_id job_id FROM catalog_manifests m JOIN catalog_sync_jobs j ON j.generation_id=m.generation_id WHERE m.generation_id=?",id);
        if(!existing.isEmpty())return receipt(publicId,g,existing.get(0),"REUSED_FROZEN_BYTES");
        if(!List.of("BOOTSTRAP","AVAILABLE").contains(publication.get("state")))throw new CatalogSyncException("SYNC_PUBLICATION_NOT_STABLE");
        if(!Objects.equals(g.get("parent_id"),publication.get("active_generation_id")))throw new CatalogSyncException("SYNC_PARENT_MISMATCH");
        if(!"STAGED".equals(g.get("state"))||g.get("manifest_hash")!=null)throw new CatalogSyncException("SYNC_GENERATION_NOT_STAGED");
        var categories=jdbc.query("SELECT c.id,c.public_id,c.parent_id,c.name,c.normalized_path FROM generation_categories gc JOIN categories c ON c.id=gc.category_id WHERE gc.generation_id=? ORDER BY c.public_id FOR SHARE",
                (r,n)->new Category(r.getLong(1),r.getString(2),(Long)r.getObject(3),r.getString(4),r.getString(5)),id);
        if(categories.size()>10000)throw new CatalogSyncException("SYNC_TAXONOMY_LIMIT");
        var byId=new HashMap<Long,Category>();var paths=new HashSet<String>();var taxonomy=new ArrayList<Map<String,Object>>();
        for(var c:categories){uuid(c.publicId());if(byId.put(c.id(),c)!=null||!paths.add(c.path())||c.name().isBlank())throw new CatalogSyncException("SYNC_TAXONOMY_INVALID");}
        for(var c:categories){
            var parent=c.parent()==null?null:byId.get(c.parent());
            if(c.parent()!=null&&parent==null||!c.path().equals(parent==null?c.name():parent.path()+" > "+c.name()))throw new CatalogSyncException("SYNC_TAXONOMY_INVALID");
            var seen=new HashSet<Long>();var node=c;
            while(node!=null){if(!seen.add(node.id()))throw new CatalogSyncException("SYNC_TAXONOMY_CYCLE");node=node.parent()==null?null:byId.get(node.parent());}
            var item=new LinkedHashMap<String,Object>();item.put("category_id",c.publicId());item.put("name",c.name());item.put("parent_id",parent==null?null:parent.publicId());item.put("normalized_path",c.path());item.put("leaf_label",c.name());taxonomy.add(item);
        }
        Map<String,Object> fx=null;BigDecimal rate=null;Instant updated=null;
        if(g.get("fx_snapshot_id")!=null){
            var f=jdbc.queryForMap("SELECT * FROM fx_snapshots WHERE id=? AND state='VALIDATED' FOR SHARE",g.get("fx_snapshot_id"));
            var times=jdbc.queryForObject("SELECT source_updated_at,fetched_at,next_update_at FROM fx_snapshots WHERE id=?",(r,n)->new LocalDateTime[]{r.getObject(1,LocalDateTime.class),r.getObject(2,LocalDateTime.class),r.getObject(3,LocalDateTime.class)},g.get("fx_snapshot_id"));
            f.put("source_updated_at",times[0]);f.put("fetched_at",times[1]);f.put("next_update_at",times[2]);
            rate=(BigDecimal)f.get("rate");updated=instant(f.get("source_updated_at"));
            // Historical age may expire; future/inconsistent provenance is still invalid.
            Instant fetched=instant(f.get("fetched_at"));
            if(updated.isAfter(fetched)||fetched.isAfter(clock.instant()))throw new CatalogSyncException("SYNC_FX_UNAVAILABLE");
            fx=new LinkedHashMap<>();fx.put("id",f.get("public_id"));fx.put("provider",f.get("provider"));fx.put("base",f.get("base"));fx.put("quote",f.get("quote"));fx.put("rate",decimal(rate));fx.put("source_updated_at",updated.toString());fx.put("fetched_at",instant(f.get("fetched_at")).toString());fx.put("next_update_at",f.get("next_update_at")==null?null:instant(f.get("next_update_at")).toString());fx.put("rounding","HALF_UP");fx.put("max_age_hours",72);
        }
        var media=new HashMap<Long,List<Map<String,Object>>>();
        jdbc.query("SELECT pm.revision_id,pm.position,pm.asset_id,pm.external_https_url,a.public_id,a.storage_key,a.content_type,a.byte_size,a.sha256,a.state FROM product_media pm JOIN generation_products gp ON gp.revision_id=pm.revision_id LEFT JOIN media_assets a ON a.id=pm.asset_id WHERE gp.generation_id=? FOR SHARE",r->{
            String url=r.getString(4);
            if(r.getObject(3)!=null){
                var asset=new Asset(r.getLong(3),r.getString(5),r.getString(6),r.getString(7),r.getInt(8),r.getString(9),r.getString(10));
                if(!asset.equals(checked.get(asset.id())))throw new CatalogSyncException("SYNC_MEDIA_CHANGED");
                url="/media/"+asset.publicId();
            }
            if(!CatalogMediaUrl.valid(url))throw new CatalogSyncException("SYNC_MEDIA_INVALID");
            media.computeIfAbsent(r.getLong(1),key->new ArrayList<>()).add(Map.of("position",r.getInt(2),"url",url));
        },id);
        media.values().forEach(items->items.sort(Comparator.comparingInt(item->((Number)item.get("position")).intValue())));
        // Read mapping-owned revisions, never current desired revisions on retry.
        var budget=jdbc.queryForMap("SELECT COUNT(*) product_count,COALESCE(MAX(OCTET_LENGTH(CAST(r.attributes AS CHAR CHARACTER SET utf8mb4))),0) largest,COALESCE(SUM(OCTET_LENGTH(CAST(r.attributes AS CHAR CHARACTER SET utf8mb4))),0) total FROM generation_products gp JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=?",id);
        if(((Number)budget.get("product_count")).longValue()>40000)throw new CatalogSyncException("SYNC_PRODUCT_COUNT_INVALID");
        if(((Number)budget.get("largest")).longValue()>MAX_PRODUCT)throw new CatalogSyncException("SYNC_PRODUCT_SIZE_LIMIT");
        if(((Number)budget.get("total")).longValue()>MAX_TOTAL)throw new CatalogSyncException("SYNC_TOTAL_SIZE_LIMIT");
        // MySQL filesort of large JSON can exceed sort_buffer_size even for one row. Sort only after bounded read.
        var rows=jdbc.queryForList("SELECT p.product_id,p.source,p.immediate_disabled,r.id revision_id,r.revision_no,r.category_id,r.title,r.attributes,r.actor_id,r.source_price_usd,r.pricing_mode,r.fixed_price_vnd,gp.effective_price_vnd,gp.fx_snapshot_id,gp.sellable FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id AND r.product_id=p.id WHERE gp.generation_id=? FOR SHARE",id);
        rows.sort(Comparator.comparing(r->(String)r.get("product_id")));
        if(rows.size()>40000||rows.size()!=((Number)g.get("product_count")).longValue())throw new CatalogSyncException("SYNC_PRODUCT_COUNT_INVALID");
        var chunks=new ArrayList<Chunk>();var buffer=new ByteArrayOutputStream();buffer.writeBytes("{\"products\":[".getBytes(StandardCharsets.UTF_8));int count=0;long total=0;
        var ids=new HashSet<String>();
        for(var r:rows){
            String productId=(String)r.get("product_id");if(!productId.matches("[A-Za-z0-9_-]{1,64}")||!ids.add(productId))throw new CatalogSyncException("SYNC_PRODUCT_ID_INVALID");
            var category=byId.get(((Number)r.get("category_id")).longValue());if(category==null)throw new CatalogSyncException("SYNC_CATEGORY_MISSING");
            var attrs=json.readTree((String)r.get("attributes"));validateAttributes(attrs,r,category);
            attrs=CatalogManualProjection.project(attrs,(String)r.get("source"),r.get("actor_id")!=null);
            BigDecimal usd=(BigDecimal)r.get("source_price_usd"),price=(BigDecimal)r.get("effective_price_vnd");
            boolean sellable=Boolean.TRUE.equals(r.get("sellable"))&&!Boolean.TRUE.equals(r.get("immediate_disabled"));
            String mode=(String)r.get("pricing_mode");Object mappingFx=r.get("fx_snapshot_id");
            if(mode.equals("FIXED_VND")){
                if(mappingFx!=null||price==null||price.compareTo((BigDecimal)r.get("fixed_price_vnd"))!=0)throw new CatalogSyncException("SYNC_PRICE_INVALID");
            }else{
                if(price!=null&&(fx==null||!Objects.equals(mappingFx,g.get("fx_snapshot_id"))||price.compareTo(usd.multiply(rate).setScale(0,java.math.RoundingMode.HALF_UP))!=0))throw new CatalogSyncException("SYNC_PRICE_INVALID");
                // Historical replay keeps exact mapping prices/FX. Runtime eligibility still enforces72h.
                // User approved14/10: drain FIFO history before appending a fresh FX generation.
            }
            if(sellable&&(((String)r.get("title")).isBlank()||price==null||price.signum()<=0))throw new CatalogSyncException("SYNC_SELLABLE_INVALID");
            var product=new LinkedHashMap<String,Object>();product.put("product_id",productId);product.put("content_revision",r.get("revision_no"));product.put("category_id",category.publicId());product.put("sellable",sellable);product.put("source",r.get("source"));product.put("attributes",attrs);product.put("source_price_usd",usd==null?null:decimal(usd));product.put("pricing_mode",mode);product.put("effective_price_vnd",price==null?null:price.toBigIntegerExact());product.put("fx_snapshot_id",mappingFx==null?null:fx.get("id"));
            if(media.containsKey(((Number)r.get("revision_id")).longValue()))product.put("media",media.get(((Number)r.get("revision_id")).longValue()));
            byte[] bytes=json.writeValueAsBytes(product);if(bytes.length>MAX_PRODUCT)throw new CatalogSyncException("SYNC_PRODUCT_SIZE_LIMIT");
            if(buffer.size()+bytes.length+(count==0?0:1)+2>MAX_BODY){buffer.writeBytes(new byte[]{']','}'});byte[] body=buffer.toByteArray();chunks.add(new Chunk(chunks.size(),body,count));total+=body.length;buffer.reset();buffer.writeBytes("{\"products\":[".getBytes(StandardCharsets.UTF_8));count=0;}
            if(count>0)buffer.write(',');buffer.writeBytes(bytes);count++;
            if(total+buffer.size()>MAX_TOTAL)throw new CatalogSyncException("SYNC_TOTAL_SIZE_LIMIT");
        }
        if(count>0){buffer.writeBytes(new byte[]{']','}'});byte[] body=buffer.toByteArray();chunks.add(new Chunk(chunks.size(),body,count));total+=body.length;}
        var queued=jdbc.queryForList("SELECT * FROM catalog_sync_jobs WHERE generation_id=? FOR UPDATE",id);
        if(!queued.isEmpty()){
            var q=queued.get(0);
            if(!"QUEUED".equals(q.get("state"))||!"MANIFEST".equals(q.get("phase"))||((Number)q.get("attempts")).intValue()!=0||((Number)q.get("revision")).longValue()!=0||q.get("lease_owner")!=null||q.get("lease_until")!=null||q.get("preparation_deadline_at")!=null)throw new CatalogSyncException("SYNC_JOB_NOT_PRISTINE");
        }
        String job=queued.isEmpty()?UUID.randomUUID().toString():(String)queued.get(0).get("public_id");var manifest=new LinkedHashMap<String,Object>();
        manifest.put("job_id",job);manifest.put("parent_version",g.get("parent_public_id"));manifest.put("schema_version",g.get("schema_version"));manifest.put("product_count",rows.size());manifest.put("chunks",chunks.stream().map(c->Map.of("number",c.number(),"sha256",CatalogSourceReader.sha256(c.body()))).toList());manifest.put("fx_snapshot",fx);manifest.put("taxonomy_count",taxonomy.size());manifest.put("taxonomy",taxonomy);
        byte[] body=json.writeValueAsBytes(manifest);total+=body.length;
        if(body.length>MAX_BODY||total>MAX_TOTAL)throw new CatalogSyncException("SYNC_MANIFEST_SIZE_LIMIT");
        String hash=CatalogSourceReader.sha256(body);LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        jdbc.update("INSERT INTO catalog_manifests(generation_id,job_public_id,sha256,body,chunk_count,taxonomy_count,frozen_at) VALUES(?,?,?,?,?,?,?)",id,job,hash,body,chunks.size(),taxonomy.size(),now);
        jdbc.batchUpdate("INSERT INTO catalog_chunks(generation_id,number,sha256,body,product_count) VALUES(?,?,?,?,?)",chunks,32,(s,c)->{s.setLong(1,id);s.setInt(2,c.number());s.setString(3,CatalogSourceReader.sha256(c.body()));s.setBytes(4,c.body());s.setInt(5,c.count());});
        if(queued.isEmpty())jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,next_attempt_at,created_at,updated_at) VALUES(?,?,'QUEUED',?,?,?)",job,id,now,now,now);
        else jdbc.update("UPDATE catalog_sync_jobs SET error_code=NULL,next_attempt_at=?,updated_at=? WHERE generation_id=?",now,now,id);
        jdbc.update("UPDATE catalog_generations SET state='PREPARING',manifest_hash=? WHERE id=?",hash,id);
        return new Receipt(publicId,job,hash,rows.size(),chunks.size(),taxonomy.size(),total,"FROZEN_NOT_PUBLISHED");
    }
    private Receipt receipt(String publicId,Map<String,Object> g,Map<String,Object> m,String outcome){
        byte[] body=(byte[])m.get("body");if(!CatalogSourceReader.sha256(body).equals(m.get("sha256"))||!Objects.equals(m.get("sha256"),g.get("manifest_hash"))||!Objects.equals(m.get("job_id"),m.get("job_public_id")))throw new CatalogSyncException("SYNC_STORED_HASH_INVALID");
        var chunks=jdbc.queryForList("SELECT number,sha256,body,product_count FROM catalog_chunks WHERE generation_id=? ORDER BY number",g.get("id"));long total=body.length,products=0;
        for(int i=0;i<chunks.size();i++){var c=chunks.get(i);byte[] bytes=(byte[])c.get("body");if(((Number)c.get("number")).intValue()!=i||!CatalogSourceReader.sha256(bytes).equals(c.get("sha256")))throw new CatalogSyncException("SYNC_STORED_HASH_INVALID");total+=bytes.length;products+=((Number)c.get("product_count")).longValue();}
        if(chunks.size()!=((Number)m.get("chunk_count")).intValue()||products!=((Number)g.get("product_count")).longValue())throw new CatalogSyncException("SYNC_STORED_COUNT_INVALID");
        return new Receipt(publicId,(String)m.get("job_id"),(String)m.get("sha256"),products,chunks.size(),((Number)m.get("taxonomy_count")).intValue(),total,outcome);
    }
    private static void validateAttributes(JsonNode attrs,Map<String,Object> product,Category category){
        if(!attrs.isObject())throw new CatalogSyncException("SYNC_ATTRIBUTES_INVALID");
        if(!Set.of("DATASET1","ADMIN").contains(product.get("source")))throw new CatalogSyncException("SYNC_ATTRIBUTES_INVALID");
        var names=new HashSet<String>();attrs.properties().forEach(e->{names.add(e.getKey());if(!e.getValue().isString()&&!e.getValue().isNull())throw new CatalogSyncException("SYNC_ATTRIBUTES_INVALID");});
        String path=String.join(" > ",Arrays.stream(attrs.path("category_path").asString().split(">",-1)).map(String::strip).toList());
        if(!names.equals(new HashSet<>(CatalogSourceReader.HEADERS))||!attrs.path("product_id").asString().equals(product.get("product_id"))||!attrs.path("title").asString().equals(product.get("title"))||!path.equals(category.path())||!attrs.path("leaf_category").asString().strip().equals(category.name()))throw new CatalogSyncException("SYNC_ATTRIBUTES_INVALID");
    }
    static void uuid(String value){try{if(value==null||!UUID.fromString(value).toString().equals(value))throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw new CatalogSyncException("SYNC_UUID_INVALID");}}
    private static String decimal(BigDecimal value){return value.stripTrailingZeros().toPlainString();}
    private static Instant instant(Object value){if(value instanceof LocalDateTime time)return time.toInstant(ZoneOffset.UTC);throw new CatalogSyncException("SYNC_TIMESTAMP_INVALID");}
}
