package thesis.webplatform.catalog.sync;

import java.math.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.util.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.catalog.CatalogSourceReader;

/** Recomputes content proofs from immutable wire bytes, one chunk at a time.
 * Index vector bytes stay in AI; authenticated proof must bind their refs,
 * hashes, model and query coverage to the exact frozen web generation. */
public final class CatalogProofVerifier {
    public static final String MODEL="sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2@e8f8c211226b894fcb81acc59f3b34ba3efd5f42";
    private static final ObjectMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    public record Expected(String version,String job,String manifestHash,String fx,long count,List<String> chunks,
            String catalogHash,String pricingHash,String taxonomyHash,Set<String> products,Set<String> categories,List<String> duplicateLeaves,String idRevisionHash) {}

    public static final class Builder {
        private final String version,job,hash,fx;
        private final JsonNode manifest;
        private final MessageDigest catalog=digest(),pricing=digest();
        private final Set<String> products=new HashSet<>(),categories=new HashSet<>();
        private final List<String> chunks=new ArrayList<>();
        private final Map<String,Integer> leaves=new TreeMap<>();
        private final tools.jackson.databind.node.ArrayNode revisions=JSON.createArrayNode();
        private int next;private String previous;private long bytes;
        public Builder(String version,String job,String hash,byte[] body){
            CatalogFreezeService.uuid(version);CatalogFreezeService.uuid(job);require(hash!=null&&hash.matches("[a-f0-9]{64}"));
            require(body!=null&&body.length<=CatalogFreezeService.MAX_BODY&&CatalogSourceReader.sha256(body).equals(hash));
            this.version=version;this.job=job;this.hash=hash;manifest=parse(body);bytes=body.length;
            equal(manifest,"job_id",job);equal(manifest,"schema_version","catalog-v1");
            require(manifest.path("chunks").isArray()&&manifest.path("taxonomy").isArray());
            require(number(manifest.path("product_count"))<=40000&&number(manifest.path("taxonomy_count"))==manifest.path("taxonomy").size());
            var fxNode=manifest.get("fx_snapshot");require(fxNode!=null&&(fxNode.isNull()||fxNode.isObject()));
            fx=fxNode.isNull()?null:string(fxNode.path("id"));
            if(fx!=null)CatalogFreezeService.uuid(fx);
            for(var c:manifest.path("taxonomy")){
                String id=string(c.path("category_id"));CatalogFreezeService.uuid(id);require(categories.add(id));
                leaves.merge(string(c.path("leaf_label")),1,Integer::sum);
            }
            require(categories.size()<=10000);
            for(var c:manifest.path("taxonomy"))require(c.has("parent_id")&&(c.path("parent_id").isNull()||categories.contains(string(c.path("parent_id")))));
            catalog.update((byte)'[');pricing.update((byte)'[');
        }
        public void accept(int number,byte[] body){
            require(number==next&&number<manifest.path("chunks").size()&&body!=null&&body.length<=CatalogFreezeService.MAX_BODY);
            bytes+=body.length;require(bytes<=CatalogFreezeService.MAX_TOTAL);
            var reference=manifest.path("chunks").get(number);require(number(reference.path("number"))==number);
            String chunkHash=string(reference.path("sha256"));require(CatalogSourceReader.sha256(body).equals(chunkHash));chunks.add(chunkHash);
            var array=parse(body).path("products");require(array.isArray()&&array.size()>0);
            for(var p:array){
                String id=string(p.path("product_id"));require(id.matches("[A-Za-z0-9_-]{1,64}")&&(previous==null||previous.compareTo(id)<0)&&products.add(id));
                previous=id;require(products.size()<=40000);
                revisions.add(JSON.createArrayNode().add(id).add(p.path("content_revision")).add(p.path("category_id")));
                var attrs=p.path("attributes");require(attrs.isObject()&&attrs.size()==CatalogSourceReader.HEADERS.size());
                for(String key:CatalogSourceReader.HEADERS)require(attrs.has(key)&&(attrs.get(key).isString()||attrs.get(key).isNull()));
                equal(attrs,"product_id",id);require(categories.contains(string(p.path("category_id"))));
                require(p.path("sellable").isBoolean()&&number(p.path("content_revision"))>=1);
                String mode=string(p.path("pricing_mode"));require(Set.of("USD_DERIVED","FIXED_VND").contains(mode));
                String source=string(p.path("source"));require(Set.of("DATASET1","ADMIN").contains(source));
                var price=p.get("effective_price_vnd");require(price!=null&&(price.isNull()||price.isIntegralNumber()));
                BigDecimal vnd=price.isNull()?null:new BigDecimal(price.toString());
                require(vnd==null||vnd.signum()>0&&vnd.precision()<=20);
                var sourcePrice=p.get("source_price_usd");require(sourcePrice!=null&&(sourcePrice.isNull()||sourcePrice.isString()));
                String usd=sourcePrice.isNull()?null:decimal(sourcePrice.asString()).toString();
                var productFx=p.get("fx_snapshot_id");require(productFx!=null&&(productFx.isNull()||productFx.isString()));
                if(mode.equals("FIXED_VND"))require(productFx.isNull()&&vnd!=null);
                else if(vnd!=null){
                    require(fx!=null&&usd!=null&&fx.equals(string(productFx)));
                    BigDecimal rate=decimal(string(manifest.path("fx_snapshot").path("rate")));
                    require(decimal(usd).multiply(rate).setScale(0,RoundingMode.HALF_UP).compareTo(vnd)==0);
                }else require(productFx.isNull());
                require(!p.path("sellable").asBoolean()||vnd!=null);
                var media=JSON.createArrayNode();var images=new TreeMap<Long,String>();
                if(p.has("media")){
                    require(p.path("media").isArray()&&p.path("media").size()<=10);
                    for(var image:p.path("media")){
                        long position=number(image.path("position"));String url=string(image.path("url"));
                        require(position<=9&&CatalogMediaUrl.valid(url)&&images.put(position,url)==null);
                    }
                }
                images.forEach((position,url)->media.add(JSON.createArrayNode().add(position).add(url)));
                var row=JSON.createArrayNode().add(id).add(p.path("content_revision")).add(attrs).add(source).add(p.path("sellable"))
                        .add(p.path("category_id")).add(usd).add(mode).add(price).add(productFx).add(media);
                var priceRow=JSON.createArrayNode().add(id).add(mode).add(price).add(productFx);
                if(products.size()>1){catalog.update((byte)',');pricing.update((byte)',');}
                catalog.update(canonical(row));pricing.update(canonical(priceRow));
            }
            next++;
        }
        public Expected finish(){
            require(next==manifest.path("chunks").size()&&products.size()==number(manifest.path("product_count")));
            catalog.update((byte)']');pricing.update((byte)']');
            var taxonomy=JSON.createArrayNode();
            var nodes=new ArrayList<JsonNode>();manifest.path("taxonomy").forEach(nodes::add);
            nodes.stream().sorted(Comparator.comparing(c->string(c.path("category_id"))))
                    .forEach(c->taxonomy.add(JSON.createArrayNode().add(c.path("category_id")).add(c.path("parent_id")).add(c.path("normalized_path")).add(c.path("leaf_label"))));
            return new Expected(version,job,hash,fx,products.size(),List.copyOf(chunks),hex(catalog.digest()),hex(pricing.digest()),
                    CatalogSourceReader.sha256(canonical(taxonomy)),Set.copyOf(products),Set.copyOf(categories),
                    leaves.entrySet().stream().filter(e->e.getValue()>1).map(Map.Entry::getKey).sorted(CatalogProofVerifier::unicodeCompare).toList(),CatalogSourceReader.sha256(canonical(revisions)));
        }
    }

    public static void verify(Expected e,JsonNode proof){
        try{
            require(proof!=null&&proof.isObject()&&JSON.writeValueAsBytes(proof).length<=CatalogSyncHttpClient.MAX_RESPONSE);
            String schema=string(proof.path("proof_schema_version"));
            require(Set.of("catalog-proof-v1","catalog-proof-v2","catalog-proof-v3").contains(schema));
            if(!schema.equals("catalog-proof-v3"))require(!proof.has("reranker")&&!proof.has("base_retrieval_proof_sha256"));
            if(schema.equals("catalog-proof-v1"))require(!proof.has("retrieval")&&!proof.has("base_proof_sha256"));
            equal(proof,"schema_version","catalog-v1");
            equal(proof,"version",e.version());equal(proof,"job_id",e.job());equal(proof,"manifest_sha256",e.manifestHash());
            require(number(proof.path("product_count"))==e.count()&&number(proof.path("unique_id_count"))==e.count());
            var hashes=proof.path("chunk_hashes");require(hashes.isArray()&&hashes.size()==e.chunks().size());
            for(int i=0;i<hashes.size();i++)require(string(hashes.get(i)).equals(e.chunks().get(i)));
            String attempt=index(proof.path("product_index"),e.version(),"products",e.count());
            require(attempt.equals(index(proof.path("category_index"),e.version(),"categories",e.categories().size())));
            equal(proof.path("catalog"),"sha256",e.catalogHash());equal(proof.path("catalog"),"full_content_validation","PASS");
            var pricing=proof.path("pricing");equal(pricing,"sha256",e.pricingHash());equal(pricing,"rounding","HALF_UP");
            require(number(pricing.path("max_age_hours"))==72&&pricing.path("eligibility_rechecked_at_query").isBoolean()&&pricing.path("eligibility_rechecked_at_query").asBoolean());
            require(pricing.has("fx_snapshot_id")&&(e.fx()==null?pricing.path("fx_snapshot_id").isNull():e.fx().equals(string(pricing.path("fx_snapshot_id")))));
            var taxonomy=proof.path("taxonomy");equal(taxonomy,"sha256",e.taxonomyHash());require(number(taxonomy.path("count"))==e.categories().size());
            var duplicates=taxonomy.path("duplicate_leaf_labels");require(duplicates.isArray()&&duplicates.size()==e.duplicateLeaves().size());
            for(int i=0;i<duplicates.size();i++)require(string(duplicates.get(i)).equals(e.duplicateLeaves().get(i)));
            query(proof.path("queries").path("products"),e.products());query(proof.path("queries").path("categories"),e.categories());
            if(Set.of("catalog-proof-v2","catalog-proof-v3").contains(schema))CatalogRetrievalProofVerifier.verify(e,proof,attempt);
            if(schema.equals("catalog-proof-v3"))CatalogBgeProofVerifier.verify(e,proof,attempt);
        }catch(CatalogSyncException exc){throw exc;}catch(RuntimeException exc){throw new CatalogSyncException("SYNC_PROOF_INVALID");}
    }
    private static String index(JsonNode index,String version,String component,long count){
        equal(index,"model_version",MODEL);equal(index,"space","cosine");
        require(number(index.path("count"))==count&&number(index.path("dimension"))==384&&string(index.path("sha256")).matches("[a-f0-9]{64}"));
        String ref=string(index.path("ref")),prefix="catalog:"+version+"/",suffix="/"+component;
        require(ref.startsWith(prefix)&&ref.endsWith(suffix));String attempt=ref.substring(prefix.length(),ref.length()-suffix.length());
        CatalogFreezeService.uuid(attempt);require(UUID.fromString(attempt).version()==4);return attempt;
    }
    private static void query(JsonNode node,Set<String> ids){
        var found=node.path("ids");require(found.isArray()&&found.size()==Math.min(5,ids.size()));
        if(ids.isEmpty())equal(node,"outcome","EMPTY");
        else{equal(node,"outcome","PASS");require(node.path("cosine_distance_checked").isBoolean()&&node.path("cosine_distance_checked").asBoolean());}
        var seen=new HashSet<String>();for(var id:found)require(ids.contains(string(id))&&seen.add(string(id)));
    }
    static byte[] canonical(JsonNode node){var output=new StringBuilder();append(output,node);return output.toString().getBytes(StandardCharsets.UTF_8);}
    private static void append(StringBuilder output,JsonNode node){
        if(node.isObject()){
            output.append('{');var fields=node.properties().stream().sorted(Map.Entry.comparingByKey()).toList();
            for(int i=0;i<fields.size();i++){if(i>0)output.append(',');var field=fields.get(i);output.append(JSON.writeValueAsString(field.getKey())).append(':');append(output,field.getValue());}output.append('}');
        }else if(node.isArray()){
            output.append('[');for(int i=0;i<node.size();i++){if(i>0)output.append(',');append(output,node.get(i));}output.append(']');
        }else if(node.isString())output.append(JSON.writeValueAsString(node.asString()));
        else{require(node.isNull()||node.isBoolean()||node.isIntegralNumber());output.append(node);}
    }
    private static JsonNode parse(byte[] bytes){
        try{return JSON.readTree(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());}
        catch(CharacterCodingException|RuntimeException exc){throw new CatalogSyncException("SYNC_FROZEN_BYTES_INVALID");}
    }
    private static long number(JsonNode node){require(node.isIntegralNumber()&&node.canConvertToLong()&&node.asLong()>=0);return node.asLong();}
    private static String string(JsonNode node){require(node.isString());return node.asString();}
    private static BigDecimal decimal(String value){try{return new BigDecimal(value);}catch(NumberFormatException exc){throw new CatalogSyncException("SYNC_PROOF_INVALID");}}
    private static int unicodeCompare(String a,String b){
        var left=a.codePoints().iterator();var right=b.codePoints().iterator();
        while(left.hasNext()&&right.hasNext()){int order=Integer.compare(left.nextInt(),right.nextInt());if(order!=0)return order;}
        return Boolean.compare(left.hasNext(),right.hasNext());
    }
    private static void equal(JsonNode node,String field,String expected){require(expected.equals(string(node.path(field))));}
    private static void require(boolean value){if(!value)throw new CatalogSyncException("SYNC_PROOF_INVALID");}
    private static MessageDigest digest(){try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException exc){throw new IllegalStateException(exc);}}
    private static String hex(byte[] value){return HexFormat.of().formatHex(value);}
    private CatalogProofVerifier(){}
}
