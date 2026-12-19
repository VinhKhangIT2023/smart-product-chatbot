package thesis.webplatform.catalog.sync;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;
import thesis.webplatform.catalog.CatalogSourceReader;
import thesis.webplatform.catalog.admin.CatalogGenerationWriter;
import thesis.webplatform.config.MySqlTargetGuard;
import static org.assertj.core.api.Assertions.*;

/** Explicit D6/M6 operator, excluded from ordinary tests; never targets demo or migrates. */
@EnabledIfSystemProperty(named="aiu06.catalog",matches="true")
class Aiu06CatalogOperatorTest {
    static final String URL="jdbc:mysql://localhost:3306/thesis_web_aiu_staging?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    static final List<String> TABLES=List.of("categories","products","product_revisions","product_media","media_assets","inventory",
        "fx_snapshots","fx_fetch_control","catalog_generations","generation_categories","generation_products","catalog_manifests","catalog_chunks","catalog_sync_jobs","catalog_imports","publication_control",
        "accounts","conversations","chat_turns","turn_recommendations","product_feedback","carts","orders","payment_attempts","stock_movements","flyway_schema_history");
    final ObjectMapper json=new ObjectMapper();
    final Path hub=Path.of("../thesis-hub").toAbsolutePath().normalize();
    final Path input=Path.of("../ai-service/tmp/aiu-staging/aiu06/public-input/full01").toAbsolutePath().normalize();
    final Path evidence=hub.resolve("docs/verification/evidence/2026-10-28-aiu-06");
    JdbcTemplate jdbc;TransactionTemplate tx;JsonNode manifest,plan,fx;String artifactHash;
    Map<String,JsonNode> source=new TreeMap<>();
    record Run(String generation,String job,String outcome){}

    @Test void explicitStagingCatalogOperation()throws Exception{
        String action=System.getProperty("aiu06.catalog.action");
        assertThat(action).isIn("REHEARSE","APPLY","VERIFY");
        Path target=Path.of(System.getProperty("aiu06.catalog.receipt")).toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize());
        assertThat(Files.exists(target)).isFalse();
        var receipt=new LinkedHashMap<String,Object>();receipt.put("utc",Instant.now().toString());receipt.put("action",action);receipt.put("demo_writes",0);receipt.put("provider_http",0);
        try{
            load();
            var ds=new DriverManagerDataSource(URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD"));
            MySqlTargetGuard.checkStagingUrl(URL);jdbc=new JdbcTemplate(ds);tx=new TransactionTemplate(new JdbcTransactionManager(ds));
            assertThat(jdbc.queryForObject("SELECT CONCAT(VERSION(),'|',@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class))
                .isEqualTo("8.0.46|c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            String cipher=jdbc.queryForObject("SHOW SESSION STATUS LIKE 'Ssl_cipher'",(r,n)->r.getString(2));assertThat(cipher).isNotBlank();
            assertThat(jdbc.queryForObject("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1",Integer.class)).isEqualTo(19);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history",Long.class)).isEqualTo(19);
            Map<String,Object> before=snapshot();receipt.put("before",before);receipt.put("artifact_sha256",artifactHash);
            if(action.equals("REHEARSE")){
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_imports WHERE artifact_sha256=?",Long.class,artifactHash)).isZero();
                try{
                    tx.executeWithoutResult(status->importCatalog("AFTER_REVISIONS"));
                    throw new AssertionError("Injected transaction failure did not fire");
                }catch(InjectedFailure expected){receipt.put("injected_failure_rollback",true);}
                assertThat(snapshot()).isEqualTo(before);
                Run run=tx.execute(status->{var result=importCatalog(null);validate(result);status.setRollbackOnly();return result;});
                receipt.put("rollback_generation",run.generation());receipt.put("full_import_rollback",true);
                assertThat(snapshot()).isEqualTo(before);
                receipt.put("note","Auto-increment gaps from rolled-back INSERTs are expected; no rows or pointers retained.");
            }else if(action.equals("APPLY")){
                var rehearsal=json.readTree(Files.readAllBytes(Path.of(System.getProperty("aiu06.catalog.rehearsal"))));
                assertThat(rehearsal.path("status").asString()).isEqualTo("PASS");
                assertThat(rehearsal.path("action").asString()).isEqualTo("REHEARSE");
                assertThat(rehearsal.path("artifact_sha256").asString()).isEqualTo(artifactHash);
                JsonNode beforeNode=json.valueToTree(before);assertThat(beforeNode).isEqualTo(rehearsal.path("before"));
                Run run=tx.execute(status->{var result=importCatalog(null);validate(result);return result;});
                receipt.put("generation",run.generation());receipt.put("job",run.job());receipt.put("outcome",run.outcome());
                var after=snapshot();receipt.put("after",after);preserved(before,after);
                // Same input must be a read-only reuse, never another generation or stock reset.
                Run reused=tx.execute(status->importCatalog(null));assertThat(reused.generation()).isEqualTo(run.generation());
                assertThat(reused.outcome()).isEqualTo("REUSED_WITHOUT_RESET");assertThat(snapshot()).isEqualTo(after);
                receipt.put("idempotency","PASS_NO_WRITES");
            }else{
                Run run=tx.execute(status->importCatalog(null));assertThat(run.outcome()).isEqualTo("REUSED_WITHOUT_RESET");
                validate(run);assertThat(snapshot()).isEqualTo(before);receipt.put("generation",run.generation());receipt.put("job",run.job());
                receipt.put("idempotency","PASS_NO_WRITES");
            }
            receipt.put("status","PASS");receipt.put("scope","REAL_MYSQL_ADDITIVE_STAGING_IMPORT_NO_PUBLICATION");
        }catch(Throwable failure){
            receipt.put("status","FAIL");receipt.put("safe_error_type",failure.getClass().getSimpleName());throw failure;
        }finally{Files.writeString(target,json.writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);}
    }

    void load()throws Exception{
        var d6=json.readTree(Files.readAllBytes(evidence.resolve("approval03.json")));
        var m6=json.readTree(Files.readAllBytes(evidence.resolve("approval04.json")));
        assertThat(d6.path("D6").path("choice").asString()).isEqualTo("D6-A");assertThat(d6.path("D6").path("approved").asBoolean()).isTrue();
        assertThat(m6.path("M6").path("choice").asString()).isEqualTo("M6-A");assertThat(m6.path("M6").path("approved").asBoolean()).isTrue();
        var exported=json.readTree(Files.readAllBytes(evidence.resolve("public-export01.json")));
        for(var entry:exported.path("files").properties()){
            Path path=Path.of(entry.getKey()).toAbsolutePath().normalize();assertThat(path.startsWith(input)).isTrue();
            byte[] body=Files.readAllBytes(path);assertThat(body.length).isEqualTo(entry.getValue().path("bytes").asInt());
            assertThat(CatalogSourceReader.sha256(body)).isEqualTo(entry.getValue().path("sha256").asString());
        }
        var reviewed=json.readTree(Files.readAllBytes(evidence.resolve("catalog-plan01.json")));
        byte[] planBody=Files.readAllBytes(input.resolve("catalog-plan01-proposed.json"));
        assertThat(CatalogSourceReader.sha256(planBody)).isEqualTo(reviewed.path("proposed_plan_sha256").asString());
        plan=json.readTree(planBody);assertThat(plan.path("conflicts").isEmpty()).isTrue();
        manifest=json.readTree(Files.readAllBytes(input.resolve("demo-public/manifest.json")));
        for(var chunk:manifest.path("chunks")){
            byte[] bytes=Files.readAllBytes(input.resolve(String.format(Locale.ROOT,"demo-public/chunk-%05d.json",chunk.path("number").asInt())));
            assertThat(CatalogSourceReader.sha256(bytes)).isEqualTo(chunk.path("sha256").asString());
            for(var product:json.readTree(bytes).path("products"))assertThat(source.put(product.path("product_id").asString(),product)).isNull();
        }
        assertThat(source).hasSize(15718);assertThat(plan.path("products").size()).isEqualTo(15719);assertThat(plan.path("categories").size()).isEqualTo(1328);
        var fxReceipt=json.readTree(Files.readAllBytes(evidence.resolve("fx-source01.json")));
        assertThat(fxReceipt.path("status").asString()).isEqualTo("PASS");fx=fxReceipt.path("snapshot");
        var wireFx=manifest.path("fx_snapshot");assertThat(fx.path("public_id").asString()).isEqualTo(wireFx.path("id").asString());
        assertThat(new BigDecimal(fx.path("rate").asString())).isEqualByComparingTo(new BigDecimal(wireFx.path("rate").asString()));
        for(String name:List.of("source_updated_at","fetched_at","next_update_at"))assertThat(Instant.parse(fx.path(name).asString())).isEqualTo(Instant.parse(wireFx.path(name).asString()));
        assertThat(fx.path("response_hash").asString()).matches("[a-f0-9]{64}");assertThat(fx.path("state").asString()).isEqualTo("VALIDATED");
        var binding=json.createObjectNode().put("source_manifest",plan.path("source_manifest_sha256").asString())
            .put("plan",CatalogSourceReader.sha256(planBody)).put("fx",CatalogSourceReader.sha256(CatalogProofVerifier.canonical(fx)))
            .put("D6","D6-A").put("M6","M6-A");
        artifactHash=CatalogSourceReader.sha256(CatalogProofVerifier.canonical(binding));
    }

    Run importCatalog(String fault){
        var writer=new CatalogGenerationWriter(jdbc,Clock.systemUTC());writer.lock();writer.requireStable();
        var existing=jdbc.queryForList("SELECT g.public_id,j.public_id job FROM catalog_imports i JOIN catalog_generations g ON g.id=i.generation_id JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE i.artifact_sha256=?",artifactHash);
        if(!existing.isEmpty())return new Run((String)existing.get(0).get("public_id"),(String)existing.get(0).get("job"),"REUSED_WITHOUT_RESET");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM categories",Long.class)).isEqualTo(7);
        var active=jdbc.queryForMap("SELECT g.public_id,g.manifest_hash FROM publication_control p JOIN catalog_generations g ON g.id=p.active_generation_id WHERE p.id=1");
        assertThat(active.get("public_id")).isEqualTo("ec7f846b-68cc-4c08-9816-8ad216fddf29");
        assertThat(active.get("manifest_hash")).isEqualTo("e91cb499c85fc56368e01ae92108c97ab2d0b4820ddf9fe14c43bba52c2796aa");
        assertThat(jdbc.queryForObject("SELECT state FROM fx_fetch_control WHERE id=1",String.class)).isEqualTo("IDLE");
        assertThat(jdbc.queryForObject("SELECT stage_pending FROM fx_fetch_control WHERE id=1",Boolean.class)).isFalse();
        var categories=new HashMap<String,Long>();jdbc.query("SELECT id,normalized_path FROM categories FOR UPDATE",(org.springframework.jdbc.core.RowCallbackHandler)r->categories.put(r.getString(2),r.getLong(1)));
        LocalDateTime now=LocalDateTime.ofInstant(Instant.now(),ZoneOffset.UTC);
        for(var category:plan.path("categories")){
            String path=category.path("path").asString(),parent=category.path("parent_path").isNull()?null:category.path("parent_path").asString();
            assertThat(categories.containsKey(path)).isFalse();if(parent!=null)assertThat(categories).containsKey(parent);
            // This is staging import attribution, not a copied actor or claimed original owner.
            String origin=source.values().stream().anyMatch(p->p.path("source").asString().equals("DATASET1")&&
                (p.path("attributes").path("category_path").asString().equals(path)||p.path("attributes").path("category_path").asString().startsWith(path+" > ")))?"DATASET1":"ADMIN";
            jdbc.update("INSERT INTO categories(public_id,parent_id,name,normalized_path,path_hash,state,source,created_at,updated_at) VALUES(?,?,?,?,?,'PENDING',?,?,?)",
                category.path("public_id").asString(),parent==null?null:categories.get(parent),path.contains(" > ")?path.substring(path.lastIndexOf(" > ")+3):path,path,CatalogSourceReader.sha256(path.getBytes(StandardCharsets.UTF_8)),origin,now,now);
            categories.put(path,jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,category.path("public_id").asString()));
        }
        var products=new HashMap<String,Long>();jdbc.query("SELECT id,product_id FROM products FOR UPDATE",(org.springframework.jdbc.core.RowCallbackHandler)r->products.put(r.getString(2),r.getLong(1)));
        var revisions=new HashMap<String,Long>();int omitted=0;
        for(var operation:plan.path("products")){
            String key=operation.path("product_id").asString(),kind=operation.path("operation").asString();
            if(kind.equals("RETAIN_STAGING_ONLY_ADMIN")){
                assertThat(jdbc.queryForObject("SELECT r.revision_no FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id WHERE p.product_id=?",Long.class,key)).isEqualTo(operation.path("local_revision").asLong());continue;
            }
            var product=source.get(key);assertThat(product).isNotNull();
            assertThat(CatalogSourceReader.sha256(CatalogProofVerifier.canonical(product))).isEqualTo(operation.path("source_document_sha256").asString());
            var attrs=product.path("attributes").deepCopy().asObject();
            boolean missing=product.path("media").size()!=operation.path("desired_media").size();
            if(missing){assertThat(product.path("source").asString()).isEqualTo("ADMIN");attrs.putNull("image_url");omitted++;}
            long revision=operation.path("local_revision").asLong();
            if(kind.equals("INSERT_NEW_PRODUCT")){
                assertThat(products).doesNotContainKey(key);
                jdbc.update("INSERT INTO products(product_id,source,source_locator,created_at,updated_at) VALUES(?,?,?,?,?)",key,product.path("source").asString(),
                    "AIU06/D6-A/M6-A/"+plan.path("source_manifest_sha256").asString()+"/source_revision="+product.path("content_revision").asLong()+(missing?"/MEDIA_OMITTED_NO_FILE_COPY":""),now,now);
                products.put(key,jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,key));
            }else{
                assertThat(kind).isEqualTo("APPEND_REVISION_FOR_MEDIA");
                var old=jdbc.queryForMap("SELECT r.*,p.source,c.normalized_path FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id JOIN categories c ON c.id=r.category_id WHERE p.product_id=? FOR UPDATE",key);
                assertThat(json.readTree((String)old.get("attributes"))).isEqualTo(product.path("attributes"));
                assertThat(old.get("source")).isEqualTo(product.path("source").asString());assertThat(old.get("normalized_path")).isEqualTo(operation.path("category_path").asString());
                assertThat(old.get("actor_id")).isNull();
                assertThat(((Number)old.get("revision_no")).longValue()).isLessThan(revision);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_media WHERE revision_id=?",Long.class,old.get("id"))).isZero();
            }
            long id=products.get(key);
            jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,description,attributes,source_price_usd,pricing_mode,fixed_price_vnd,source_artifact_hash,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                id,revision,categories.get(operation.path("category_path").asString()),attrs.path("title").asString(),nullable(attrs.path("description")),json.writeValueAsString(attrs),decimal(product.path("source_price_usd")),product.path("pricing_mode").asString(),
                product.path("pricing_mode").asString().equals("FIXED_VND")?new BigDecimal(product.path("effective_price_vnd").toString()):null,artifactHash,now);
            long revisionId=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=? AND revision_no=?",Long.class,id,revision);revisions.put(key,revisionId);
            jdbc.update("UPDATE products SET desired_revision_id=?,row_version=row_version+1,updated_at=? WHERE id=?",revisionId,now,id);
            if(kind.equals("INSERT_NEW_PRODUCT"))jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved,stock_version) VALUES(?,10,0,0)",id);
        }
        assertThat(omitted).isEqualTo(3);if("AFTER_REVISIONS".equals(fault))throw new InjectedFailure();
        for(var operation:plan.path("products"))for(var media:operation.path("desired_media")){
            String url=media.path("url").asString();assertThat(url.startsWith("https://")&&CatalogMediaUrl.valid(url)).isTrue();
            jdbc.update("INSERT INTO product_media(revision_id,external_https_url,position) VALUES(?,?,?)",revisions.get(operation.path("product_id").asString()),url,media.path("position").asInt());
        }
        Instant updated=Instant.parse(fx.path("source_updated_at").asString());assertThat(Duration.between(updated,Instant.now()).getSeconds()).isBetween(0L,72*3600L);
        var foundFx=jdbc.queryForList("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,fx.path("public_id").asString());
        if(foundFx.isEmpty())jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,next_update_at,fetched_at,response_hash,state,provider_uri,time_eol_unix) VALUES(?,?,?,?,?,?,?,?,?,'VALIDATED',?,?)",
            fx.path("public_id").asString(),fx.path("provider").asString(),fx.path("base").asString(),fx.path("quote").asString(),decimal(fx.path("rate")),utc(fx.path("source_updated_at")),utc(fx.path("next_update_at")),utc(fx.path("fetched_at")),fx.path("response_hash").asString(),nullable(fx.path("provider_uri")),fx.path("time_eol_unix").isNull()?null:fx.path("time_eol_unix").asLong());
        long fxId=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,fx.path("public_id").asString());
        assertThat(jdbc.queryForObject("SELECT response_hash FROM fx_snapshots WHERE id=?",String.class,fxId)).isEqualTo(fx.path("response_hash").asString());
        jdbc.update("UPDATE fx_fetch_control SET last_snapshot_id=?,revision=revision+1 WHERE id=1",fxId);
        var queued=writer.enqueue();long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,queued.generationId());
        jdbc.update("INSERT INTO catalog_imports(artifact_sha256,artifact_name,generation_id,record_count,initial_stock_on_hand,created_at) VALUES(?,?,?,15719,10,?)",artifactHash,"AIU06 D6-A M6-A public catalog + retained fixture",generation,now);
        return new Run(queued.generationId(),queued.jobId(),"ADDITIVE_STAGED_NOT_PUBLISHED");
    }

    void validate(Run run){
        long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,run.generation());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isEqualTo(15719);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM categories",Long.class)).isEqualTo(1335);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products WHERE generation_id=?",Long.class,generation)).isEqualTo(15719);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,generation)).isEqualTo(1335);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products gp JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=? AND r.pricing_mode='USD_DERIVED' AND (gp.effective_price_vnd<>ROUND(r.source_price_usd*?,0) OR gp.fx_snapshot_id IS NULL OR gp.sellable=FALSE)",Long.class,generation,decimal(fx.path("rate")))).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products gp JOIN product_media pm ON pm.revision_id=gp.revision_id WHERE gp.generation_id=?",Long.class,generation)).isEqualTo(15714);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory i JOIN products p ON p.id=i.product_id WHERE p.source_locator LIKE 'AIU06/D6-A/M6-A/%' AND (i.on_hand<>10 OR i.reserved<>0 OR i.stock_version<>0)",Long.class)).isZero();
        String state=jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,generation);
        assertThat(state).isIn("STAGED","PREPARING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_manifests WHERE generation_id=?",Long.class,generation)).isEqualTo(state.equals("STAGED")?0L:1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE generation_id=? AND state='QUEUED'",Long.class,generation)).isEqualTo(1);
        var operations=new HashMap<String,JsonNode>();for(var operation:plan.path("products"))operations.put(operation.path("product_id").asString(),operation);
        var media=new HashMap<Long,List<Map<String,Object>>>();
        jdbc.query("SELECT pm.revision_id,pm.position,pm.external_https_url FROM product_media pm JOIN generation_products gp ON gp.revision_id=pm.revision_id WHERE gp.generation_id=? ORDER BY pm.position",
            (org.springframework.jdbc.core.RowCallbackHandler)r->media.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(Map.of("position",r.getInt(2),"url",r.getString(3))),generation);
        jdbc.query("SELECT p.product_id,p.source,r.id,r.revision_no,c.normalized_path,r.attributes,r.pricing_mode,r.source_price_usd,r.fixed_price_vnd FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id JOIN categories c ON c.id=r.category_id WHERE gp.generation_id=?",
            (org.springframework.jdbc.core.RowCallbackHandler)r->{
                String key=r.getString(1);var operation=operations.remove(key);assertThat(operation).isNotNull();
                assertThat(r.getLong(4)).isEqualTo(operation.path("local_revision").asLong());
                if(operation.path("operation").asString().equals("RETAIN_STAGING_ONLY_ADMIN")){assertThat(media.getOrDefault(r.getLong(3),List.of())).isEmpty();return;}
                var expected=source.get(key);var attrs=expected.path("attributes").deepCopy().asObject();
                if(expected.path("media").size()!=operation.path("desired_media").size())attrs.putNull("image_url");
                assertThat(json.readTree(r.getString(6))).isEqualTo(attrs);assertThat(r.getString(2)).isEqualTo(expected.path("source").asString());
                assertThat(r.getString(5)).isEqualTo(operation.path("category_path").asString());assertThat(r.getString(7)).isEqualTo(expected.path("pricing_mode").asString());
                if(expected.path("source_price_usd").isNull())assertThat(r.getBigDecimal(8)).isNull();else assertThat(r.getBigDecimal(8)).isEqualByComparingTo(decimal(expected.path("source_price_usd")));
                if(expected.path("pricing_mode").asString().equals("FIXED_VND"))assertThat(r.getBigDecimal(9)).isEqualByComparingTo(decimal(expected.path("effective_price_vnd")));
                JsonNode actualMedia=json.valueToTree(media.getOrDefault(r.getLong(3),List.of()));assertThat(actualMedia).isEqualTo(operation.path("desired_media"));
            },generation);
        assertThat(operations).isEmpty();
    }

    Map<String,Object> snapshot(){
        return tx.execute(status->{
            var result=new TreeMap<String,Object>();
            for(String table:TABLES){
                var rows=jdbc.queryForList("SELECT * FROM `"+table+"` ORDER BY "+order(table));
                result.put(table,Map.of("count",rows.size(),"sha256",CatalogSourceReader.sha256(json.writeValueAsBytes(rows))));
            }
            var immutableProducts=jdbc.queryForList("SELECT id,product_id,source,immediate_disabled,created_by,source_locator,created_at FROM products WHERE source_locator IS NULL OR source_locator NOT LIKE 'AIU06/D6-A/M6-A/%' ORDER BY id");
            result.put("old_product_identity",Map.of("count",immutableProducts.size(),"sha256",CatalogSourceReader.sha256(json.writeValueAsBytes(immutableProducts))));
            var fxPolicy=jdbc.queryForList("SELECT state,lease_owner,lease_until,last_attempt_at,next_attempt_at,failure_count,error_code,stage_pending,last_generation_id FROM fx_fetch_control WHERE id=1");
            result.put("old_fx_control_policy",Map.of("count",fxPolicy.size(),"sha256",CatalogSourceReader.sha256(json.writeValueAsBytes(fxPolicy))));
            // Old revisions/mappings and frozen bodies are checked after additive writes too.
            for(String table:List.of("categories","product_revisions","product_media","inventory","fx_snapshots","catalog_generations","generation_categories","generation_products","catalog_manifests","catalog_chunks","catalog_sync_jobs")){
                String key=order(table);
                String condition=table.equals("inventory")?"product_id IN (SELECT id FROM products WHERE source_locator IS NULL OR source_locator NOT LIKE 'AIU06/D6-A/M6-A/%')":
                    table.equals("categories")?"public_id IN (SELECT category_id FROM JSON_TABLE(?, '$[*]' COLUMNS(category_id VARCHAR(36) PATH '$[0]')) t)":
                    table.equals("product_revisions")?"source_artifact_hash IS NULL OR source_artifact_hash<>?":
                    table.equals("product_media")?"revision_id NOT IN (SELECT id FROM product_revisions WHERE source_artifact_hash=?)":
                    table.equals("fx_snapshots")?"public_id<>?":
                    table.equals("catalog_generations")?"id NOT IN (SELECT generation_id FROM catalog_imports WHERE artifact_sha256=?)":
                    table.startsWith("generation_")||table.startsWith("catalog_")?"generation_id NOT IN (SELECT generation_id FROM catalog_imports WHERE artifact_sha256=?)":"1=1";
                Object[] args=table.equals("categories")?new Object[]{readCategoryIdentity()}:table.equals("fx_snapshots")?new Object[]{fx.path("public_id").asString()}:condition.contains("?")?new Object[]{artifactHash}:new Object[0];
                var rows=jdbc.queryForList("SELECT * FROM `"+table+"` WHERE "+condition+" ORDER BY "+key,args);
                result.put("old_"+table,Map.of("count",rows.size(),"sha256",CatalogSourceReader.sha256(json.writeValueAsBytes(rows))));
            }
            return result;
        });
    }
    String readCategoryIdentity(){try{return Files.readString(input.resolve("staging-category-identity.json"));}catch(Exception e){throw new IllegalStateException("CATEGORY_IDENTITY_UNREADABLE");}}
    void preserved(Map<String,Object> before,Map<String,Object> after){
        for(String table:TABLES)if(!Set.of("categories","products","product_revisions","product_media","inventory","fx_snapshots","fx_fetch_control","catalog_generations","generation_categories","generation_products","catalog_sync_jobs","catalog_imports").contains(table))assertThat(after.get(table)).as(table).isEqualTo(before.get(table));
        for(String name:before.keySet())if(name.startsWith("old_"))assertThat(after.get(name)).as(name).isEqualTo(before.get(name));
    }
    static String nullable(JsonNode node){return node.isNull()||node.isMissingNode()?null:node.asString();}
    static BigDecimal decimal(JsonNode node){return node.isNull()||node.isMissingNode()?null:new BigDecimal(node.isString()?node.asString():node.toString());}
    static LocalDateTime utc(JsonNode node){return node.isNull()?null:LocalDateTime.ofInstant(Instant.parse(node.asString()),ZoneOffset.UTC);}
    static String order(String table){return switch(table){case "inventory"->"product_id";case "generation_categories"->"generation_id,category_id";case "catalog_manifests"->"generation_id";case "catalog_chunks"->"generation_id,number";case "flyway_schema_history"->"installed_rank";default->"id";};}
    static final class InjectedFailure extends RuntimeException{}
}
