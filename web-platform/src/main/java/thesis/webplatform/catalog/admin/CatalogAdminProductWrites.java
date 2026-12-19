package thesis.webplatform.catalog.admin;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.*;
import thesis.webplatform.media.MediaMetadataService.Asset;
import static thesis.webplatform.catalog.admin.CatalogAdminAuthorization.*;

@Service
public class CatalogAdminProductWrites {
    public record Changed(String product_id,String revision,boolean disabled,String generation_id,String job_id,String state) {}
    private record Product(long id,long revisionId,boolean disabled,long rowVersion) {}
    private record Category(long id,String path,String name) {}
    private final JdbcTemplate jdbc;
    private final CatalogGenerationWriter generations;
    private final CatalogAdminReadService reads;
    private final ObjectMapper json;
    private final Clock clock;
    public CatalogAdminProductWrites(JdbcTemplate jdbc,CatalogGenerationWriter generations,CatalogAdminReadService reads,ObjectMapper json,Clock clock){this.jdbc=jdbc;this.generations=generations;this.reads=reads;this.json=json;this.clock=clock;}
    @Transactional
    public Optional<Changed> replay(AccountPrincipal actor,CatalogProductInput.Create input){generations.lock();require(jdbc,actor);return replayLocked(actor,input);}
    private Optional<Changed> replayLocked(AccountPrincipal actor,CatalogProductInput.Create input){
        String hash=CatalogSourceReader.sha256(json.writeValueAsBytes(input));
        var operations=jdbc.queryForList("SELECT payload_hash,result_json FROM client_operations WHERE owner_scope=? AND kind='CREATE_PRODUCT' AND operation_key=? FOR UPDATE","ADMIN:"+actor.id(),input.key());
        if(operations.isEmpty())return Optional.empty();var operation=operations.get(0);
        if(!hash.equals(operation.get("payload_hash")))throw error(409,"OPERATION_KEY_CONFLICT","Mã thao tác đã dùng cho dữ liệu khác. Vui lòng tải lại form.");return Optional.of(json.readValue((String)operation.get("result_json"),Changed.class));
    }
    @Transactional
    public Changed create(AccountPrincipal actor,CatalogProductInput.Create input,Map<String,Asset> assets,String requestId){
        uuid(requestId);generations.lock();require(jdbc,actor);
        String scope="ADMIN:"+actor.id(),hash=CatalogSourceReader.sha256(json.writeValueAsBytes(input));
        var previous=replayLocked(actor,input);if(previous.isPresent())return previous.get();generations.requireStable();
        var category=category(input.draft().categoryId());String code=null;
        for(int attempt=0;attempt<3;attempt++){String candidate=UUID.randomUUID().toString();if(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE product_id=?",Long.class,candidate)==0){code=candidate;break;}}
        if(code==null)throw error(503,"PRODUCT_ID_UNAVAILABLE","Chưa cấp được mã sản phẩm mới. Vui lòng thử lại sau.");
        LocalDateTime now=now();jdbc.update("INSERT INTO products(product_id,source,created_by,created_at,updated_at) VALUES(?,'ADMIN',?,?,?)",code,actor.id(),now,now);
        long product=jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,code);
        long revision=revision(product,code,1,input.draft(),category,null,actor.id(),now);
        attach(revision,input.draft().media(),assets);jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",revision,product);
        jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved,stock_version) VALUES(?,?,0,0)",product,input.stock());
        var queued=generations.enqueue();var result=new Changed(code,"1",false,queued.generationId(),queued.jobId(),"PENDING");
        audit(actor.id(),product,"CREATE_PRODUCT",null,Map.of("revision",1,"disabled",false,"on_hand",input.stock()),now,requestId);
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) VALUES(?,'CREATE_PRODUCT',?,?,?,?,'DONE',?)",scope,input.key(),hash,code,json.writeValueAsString(result),now);
        return result;
    }
    @Transactional
    public Changed edit(AccountPrincipal actor,String productId,CatalogProductInput.Edit input,Map<String,Asset> assets,String requestId){
        uuid(requestId);generations.lock();require(jdbc,actor);generations.requireStable();var product=product(productId);
        var previous=reads.detail(actor,productId);long old=Long.parseLong(previous.product().revision());
        if(old!=input.expected())throw error(409,"PRODUCT_REVISION_CONFLICT","Nội dung sản phẩm đã thay đổi. Vui lòng tải lại trước khi sửa.");
        var normalized=CatalogProductInput.edit(json.createObjectNode().put("expected_revision",old),previous).draft();
        if(input.draft().equals(normalized))return unchanged(productId,old,product.disabled());
        if(old==Long.MAX_VALUE||product.rowVersion()==Long.MAX_VALUE)throw error(409,"PRODUCT_REVISION_LIMIT","Phiên bản sản phẩm đã đạt giới hạn; cần kiểm tra trước khi sửa.");
        var category=category(input.draft().categoryId());LocalDateTime now=now();
        long revision=revision(product.id(),productId,old+1,input.draft(),category,previous.attributes(),actor.id(),now);
        attach(revision,input.draft().media(),assets);jdbc.update("UPDATE products SET desired_revision_id=?,row_version=row_version+1,updated_at=? WHERE id=?",revision,now,product.id());
        var queued=generations.enqueue();audit(actor.id(),product.id(),"EDIT_PRODUCT",Map.of("revision",old,"disabled",product.disabled()),Map.of("revision",old+1,"disabled",product.disabled()),now,requestId);
        return new Changed(productId,Long.toString(old+1),product.disabled(),queued.generationId(),queued.jobId(),"PENDING");
    }
    @Transactional
    public Changed disable(AccountPrincipal actor,String productId,long expected,String requestId){
        if(expected<=0)throw CatalogAdminReadService.invalid();uuid(requestId);generations.lock();require(jdbc,actor);generations.requireStable();var p=product(productId);
        long revision=jdbc.queryForObject("SELECT revision_no FROM product_revisions WHERE id=? AND product_id=?",Long.class,p.revisionId(),p.id());
        if(revision!=expected)throw error(409,"PRODUCT_REVISION_CONFLICT","Nội dung sản phẩm đã thay đổi. Vui lòng tải lại trước khi ngừng bán.");if(p.disabled())return unchanged(productId,revision,true);
        if(p.rowVersion()==Long.MAX_VALUE)throw error(409,"PRODUCT_REVISION_LIMIT","Phiên bản sản phẩm đã đạt giới hạn; cần kiểm tra trước khi sửa.");
        LocalDateTime now=now();jdbc.update("UPDATE products SET immediate_disabled=TRUE,row_version=row_version+1,updated_at=? WHERE id=?",now,p.id());
        var queued=generations.enqueue();audit(actor.id(),p.id(),"DISABLE",Map.of("revision",revision,"disabled",false),Map.of("revision",revision,"disabled",true),now,requestId);
        return new Changed(productId,Long.toString(revision),true,queued.generationId(),queued.jobId(),"PENDING");
    }
    private Product product(String id){
        if(id==null||!id.matches("[A-Za-z0-9_-]{1,64}"))throw CatalogAdminReadService.invalid();
        var rows=jdbc.query("SELECT id,desired_revision_id,immediate_disabled,row_version FROM products WHERE product_id=? AND archived_at IS NULL FOR UPDATE",(r,n)->new Product(r.getLong(1),r.getLong(2),r.getBoolean(3),r.getLong(4)),id);
        if(rows.isEmpty())throw error(404,"PRODUCT_NOT_FOUND","Không tìm thấy sản phẩm.");return rows.get(0);
    }
    private Category category(String id){
        var rows=jdbc.query("SELECT id,normalized_path,name FROM categories WHERE public_id=? AND archived_at IS NULL FOR SHARE",(r,n)->new Category(r.getLong(1),r.getString(2),r.getString(3)),id);if(rows.isEmpty())throw error(404,"CATEGORY_NOT_FOUND","Không tìm thấy danh mục.");return rows.get(0);
    }
    private long revision(long product,String code,long number,CatalogProductInput.Draft draft,Category category,tools.jackson.databind.JsonNode previous,long actor,LocalDateTime now){
        var attributes=new LinkedHashMap<String,String>();for(String key:CatalogSourceReader.HEADERS)attributes.put(key,previous==null||previous.path(key).isNull()||previous.path(key).isMissingNode()?null:previous.path(key).asString());
        // Preserve source revision, but derived values cannot be copied as validated evidence for manual content.
        for(String key:List.of("color","colors_json","color_status","color_rule","color_needs_review","embedding_text","has_valid_price","has_image_url","image_url_verified","dq_flags"))attributes.put(key,null);
        CatalogSourceReader.HEADERS.stream().filter(k->k.startsWith("size_")&&!k.equals("size_raw")).forEach(k->attributes.put(k,null));
        attributes.putAll(draft.attributes());attributes.put("product_id",code);attributes.put("title",draft.title());attributes.put("description",draft.description());attributes.put("category_path",category.path());attributes.put("leaf_category",category.name());
        attributes.put("main_category",category.path().split(" > ",2)[0]);attributes.put("price",draft.usd()==null?null:draft.usd().toPlainString());attributes.put("currency",draft.usd()==null?null:"USD");
        attributes.put("image_url",draft.media().stream().filter(m->m.url()!=null).findFirst().map(CatalogProductInput.Media::url).orElse(null));
        String raw=json.writeValueAsString(attributes);if(raw.getBytes(StandardCharsets.UTF_8).length>256*1024)throw CatalogAdminReadService.invalid();
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,description,attributes,source_price_usd,pricing_mode,fixed_price_vnd,actor_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",product,number,category.id(),draft.title(),draft.description(),raw,draft.usd(),draft.mode(),draft.fixed(),actor,now);
        return jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=? AND revision_no=?",Long.class,product,number);
    }
    private void attach(long revision,List<CatalogProductInput.Media> images,Map<String,Asset> checked){
        for(var image:images){
            Long assetId=null;
            if(image.assetId()!=null){
                var asset=checked.get(image.assetId());if(asset==null)throw error(409,"MEDIA_ASSET_CHANGED","Ảnh đã thay đổi; vui lòng chọn lại.");
                var rows=jdbc.query("SELECT id,storage_key,content_type,byte_size,sha256,state FROM media_assets WHERE public_id=? FOR SHARE",(r,n)->new Object[]{r.getLong(1),r.getString(2),r.getString(3),r.getInt(4),r.getString(5),r.getString(6)},image.assetId());
                if(rows.size()!=1)throw error(409,"MEDIA_ASSET_CHANGED","Ảnh đã thay đổi; vui lòng chọn lại.");var row=rows.get(0);
                if(!asset.key().equals(row[1])||!asset.type().equals(row[2])||asset.size()!=(int)row[3]||!asset.hash().equals(row[4])||!Set.of("STAGED","AVAILABLE").contains(row[5]))throw error(409,"MEDIA_ASSET_CHANGED","Ảnh đã thay đổi; vui lòng chọn lại.");assetId=(long)row[0];
            }
            jdbc.update("INSERT INTO product_media(revision_id,asset_id,external_https_url,position) VALUES(?,?,?,?)",revision,assetId,image.url(),image.position());
        }
    }
    private void audit(long actor,long product,String action,Map<String,Object> before,Map<String,Object> after,LocalDateTime now,String request){
        jdbc.update("INSERT INTO catalog_admin_audit(actor_id,target_product_id,action,before_safe,after_safe,occurred_at,request_id) VALUES(?,?,?,?,?,?,?)",actor,product,action,before==null?null:json.writeValueAsString(before),json.writeValueAsString(after),now,request);
    }
    private Changed unchanged(String id,long revision,boolean disabled){return new Changed(id,Long.toString(revision),disabled,null,null,"UNCHANGED");}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
}
