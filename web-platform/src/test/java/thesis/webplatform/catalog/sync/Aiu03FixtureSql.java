package thesis.webplatform.catalog.sync;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.*;
import thesis.webplatform.catalog.CatalogSourceReader;

/** Explicit synthetic staging seed; never an importer or demo data migration. */
final class Aiu03FixtureSql {
    static long seed(JdbcTemplate jdbc,Path root) throws Exception {
        var json=new ObjectMapper();byte[] body=Files.readAllBytes(root.resolve("manifest.json")),chunk=Files.readAllBytes(root.resolve("chunk-00000.json"));
        var m=json.readTree(body);var p=json.readTree(Files.readAllBytes(root.resolve("proof.json")));
        String version=p.path("version").asString(),hash=p.path("manifest_sha256").asString(),job=p.path("job_id").asString();
        if(!"thesis_web_aiu_staging".equals(jdbc.queryForObject("SELECT DATABASE()",String.class)))throw new IllegalStateException("Wrong staging schema");
        var existing=jdbc.queryForList("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);
        if(!existing.isEmpty()){
            long id=existing.get(0);
            // Repair only this seed's omitted reference after inspecting retained
            // frozen bytes; never rewrite manifest/chunk bodies or reset jobs.
            String frozen=jdbc.queryForObject("SELECT sha256 FROM catalog_manifests WHERE generation_id=?",String.class,id);
            if(!hash.equals(frozen))throw new IllegalStateException("Fixture frozen hash mismatch");
            jdbc.update("UPDATE catalog_generations SET manifest_hash=? WHERE id=? AND manifest_hash IS NULL AND state IN ('STAGED','PREPARING')",hash,id);
            return id;
        }
        var categories=new HashMap<String,Long>();
        for(var c:m.path("taxonomy")){
            String id=c.path("category_id").asString();var ids=jdbc.queryForList("SELECT id FROM categories WHERE public_id=?",Long.class,id);
            if(ids.isEmpty())jdbc.update("INSERT INTO categories(public_id,parent_id,name,normalized_path,path_hash,state,source,created_at,updated_at) VALUES(?,?,?,?,?,'PENDING','ADMIN',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,c.path("parent_id").isNull()?null:categories.get(c.path("parent_id").asString()),c.path("name").asString(),c.path("normalized_path").asString(),CatalogSourceReader.sha256(c.path("normalized_path").asString().getBytes(StandardCharsets.UTF_8)));
            categories.put(id,jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,id));
        }
        Long fx=null;var f=m.path("fx_snapshot");
        if(!f.isNull()){
            var ids=jdbc.queryForList("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,f.path("id").asString());
            if(ids.isEmpty())jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,next_update_at,fetched_at,response_hash,state) VALUES(?,?,'USD','VND',?,?,NULL,?,?,'VALIDATED')",f.path("id").asString(),f.path("provider").asString(),new BigDecimal(f.path("rate").asString()),utc(f.path("source_updated_at").asString()),utc(f.path("fetched_at").asString()),CatalogSourceReader.sha256(CatalogProofVerifier.canonical(f)));
            fx=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,f.path("id").asString());
        }
        Long parent=m.path("parent_version").isNull()?null:jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,m.path("parent_version").asString());
        jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,fx_snapshot_id,state,manifest_hash,product_count,schema_version,created_at) VALUES(?,?,?,'STAGED',?,?,'catalog-v1',UTC_TIMESTAMP(6))",version,parent,fx,hash,p.path("product_count").asLong());
        long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);
        for(Long category:categories.values())jdbc.update("INSERT INTO generation_categories(generation_id,category_id) VALUES(?,?)",generation,category);
        for(var product:json.readTree(chunk).path("products")){
            String id=product.path("product_id").asString(),source=product.path("source").asString();
            if(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE product_id=?",Long.class,id)==0)
                jdbc.update("INSERT INTO products(product_id,source,created_at,updated_at) VALUES(?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,source);
            long productId=jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,id),revision=product.path("content_revision").asLong();
            var attrs=product.path("attributes");
            if(jdbc.queryForObject("SELECT COUNT(*) FROM product_revisions WHERE product_id=? AND revision_no=?",Long.class,productId,revision)==0)
                jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,description,attributes,source_price_usd,pricing_mode,fixed_price_vnd,created_at) VALUES(?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(6))",productId,revision,categories.get(product.path("category_id").asString()),attrs.path("title").asString(),attrs.path("description").isNull()?null:attrs.path("description").asString(),json.writeValueAsString(attrs),product.path("source_price_usd").isNull()?null:new BigDecimal(product.path("source_price_usd").asString()),product.path("pricing_mode").asString(),product.path("pricing_mode").asString().equals("FIXED_VND")?new BigDecimal(product.path("effective_price_vnd").toString()):null);
            long revisionId=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=? AND revision_no=?",Long.class,productId,revision);
            jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",revisionId,productId);
            jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable) VALUES(?,?,?,?,?,?)",generation,productId,revisionId,product.path("effective_price_vnd").isNull()?null:new BigDecimal(product.path("effective_price_vnd").toString()),product.path("fx_snapshot_id").isNull()?null:fx,product.path("sellable").asBoolean());
            if(jdbc.queryForObject("SELECT COUNT(*) FROM inventory WHERE product_id=?",Long.class,productId)==0)jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved,stock_version) VALUES(?,10,0,0)",productId);
        }
        jdbc.update("INSERT INTO catalog_manifests(generation_id,job_public_id,sha256,body,chunk_count,taxonomy_count,frozen_at) VALUES(?,?,?,?,1,?,UTC_TIMESTAMP(6))",generation,job,hash,body,p.path("taxonomy").path("count").asLong());
        jdbc.update("INSERT INTO catalog_chunks(generation_id,number,sha256,body,product_count) VALUES(?,0,?,?,?)",generation,p.path("chunk_hashes").get(0).asString(),chunk,p.path("product_count").asLong());
        return generation;
    }
    private static LocalDateTime utc(String text){return LocalDateTime.ofInstant(Instant.parse(text),ZoneOffset.UTC);}
    private Aiu03FixtureSql(){}
}
