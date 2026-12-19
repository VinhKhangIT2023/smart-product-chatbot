package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.catalog.admin.CatalogGenerationWriter;
import thesis.webplatform.catalog.CatalogSourceReader;
import thesis.webplatform.config.MySqlTargetGuard;
import thesis.webplatform.media.MediaStorage;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;

/** One approved serial successor via the normal writer/freezer. No reimport or publish. */
@EnabledIfSystemProperty(named="aiu06.successor",matches="true")
public class Aiu06SerialSuccessorTest {
    public static void main(String[] args)throws Exception{new Aiu06SerialSuccessorTest().freezeUnchangedCatalogForNewCodeIdentity();}
    @Test void freezeUnchangedCatalogForNewCodeIdentity()throws Exception{
        var out=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
        var target=Path.of(System.getProperty("aiu06.successor.receipt")).toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(out);assertThat(Files.exists(target)).isFalse();
        var json=new ObjectMapper();var result=new LinkedHashMap<String,Object>();
        result.put("utc",Instant.now().toString());result.put("provider_http",0);result.put("demo_writes",0);
        try{
            var grant=json.readTree(Files.readAllBytes(Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/serial420-recert-approval01.json")));
            assertThat(grant.path("approved").asBoolean()).isTrue();assertThat(grant.path("scope").asString()).isEqualTo("AIU06_SERIAL420_FREE_RECERTIFICATION");
            assertThat(grant.path("max_new_generations").asInt()).isEqualTo(1);assertThat(grant.path("provider_http").asInt()).isZero();assertThat(grant.path("demo_restart").asBoolean()).isFalse();
            MySqlTargetGuard.checkStagingUrl(Aiu06CatalogOperatorTest.URL);
            var jdbc=new JdbcTemplate(new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD")));
            assertThat(jdbc.queryForObject("SELECT CONCAT(VERSION(),'|',@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class))
                .isEqualTo("8.0.46|c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)).isZero();
            long parent=jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1 AND state='AVAILABLE'",Long.class);
            String parentPublic=jdbc.queryForObject("SELECT public_id FROM catalog_generations WHERE id=?",String.class,parent);
            assertThat(parentPublic).isEqualTo("02023a06-c25b-4889-9e0f-f6074ade5f85");
            result.put("parent",parentPublic);result.put("phase","BASELINE_VERIFIED");
            var before=protectedRows(jdbc,json);
            var manager=new JdbcTransactionManager(jdbc.getDataSource());var tx=new TransactionTemplate(manager);
            var queued=tx.execute(s->new CatalogGenerationWriter(jdbc,Clock.systemUTC()).enqueue());
            result.put("generation",queued.generationId());result.put("job",queued.jobId());result.put("phase","QUEUED");
            CatalogFreezeService.uuid(queued.generationId());CatalogFreezeService.uuid(queued.jobId());
            long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,queued.generationId());
            assertThat(jdbc.queryForObject("SELECT parent_id FROM catalog_generations WHERE id=?",Long.class,generation)).isEqualTo(parent);
            assertThat(jdbc.queryForObject("SELECT public_id FROM catalog_sync_jobs WHERE generation_id=?",String.class,generation)).isEqualTo(queued.jobId());
            String columns="product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable";
            assertThat(jdbc.queryForList("SELECT "+columns+" FROM generation_products WHERE generation_id=? ORDER BY product_id",generation))
                .isEqualTo(jdbc.queryForList("SELECT "+columns+" FROM generation_products WHERE generation_id=? ORDER BY product_id",parent));
            var factory=new DefaultListableBeanFactory();
            var freezer=new CatalogFreezeService(jdbc,json,Clock.systemUTC(),manager,factory.getBeanProvider(MediaStorage.class));
            var frozen=freezer.freeze(queued.generationId());
            assertThat(frozen.productCount()).isEqualTo(15719);assertThat(frozen.taxonomyCount()).isEqualTo(1335);assertThat(frozen.chunks()).isEqualTo(37);
            var body=jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,generation);
            assertThat(CatalogSourceReader.sha256(body)).isEqualTo(frozen.manifestSha256());
            var manifest=json.readTree(body);assertThat(manifest.path("parent_version").asString()).isEqualTo(parentPublic);
            var prior=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,parent));
            for(String field:List.of("fx_snapshot","taxonomy","product_count","schema_version"))assertThat(manifest.path(field)).as(field).isEqualTo(prior.path(field));
            // A new generation may serialize object keys in another order.
            // Each frozen byte hash remains validated; compare every SKU field.
            assertThat(semanticProducts(jdbc,json,generation)).isEqualTo(semanticProducts(jdbc,json,parent));
            assertThat(protectedRows(jdbc,json)).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isEqualTo(parent);
            assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,parent)).isEqualTo("ACTIVE");
            result.put("status","PASS_FROZEN_SUCCESSOR_NOT_PUBLISHED");result.put("generation",queued.generationId());result.put("parent",parentPublic);
            result.put("manifest_sha256",frozen.manifestSha256());result.put("products",frozen.productCount());result.put("job",frozen.jobId());
            result.put("protected_rows_sha256",before);result.put("same_products_prices_taxonomy_media",true);
            result.put("freezer_outcome",frozen.outcome());result.put("reused_existing_generation",false);result.put("phase","FROZEN_VERIFIED");
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }

    private Map<String,String> protectedRows(JdbcTemplate jdbc,ObjectMapper json){
        var result=new LinkedHashMap<String,String>();
        for(String table:List.of("accounts","products","product_revisions","inventory","carts","orders","payment_attempts","stock_movements","conversations","chat_turns","turn_recommendations","product_feedback","fx_snapshots","fx_fetch_control"))
            result.put(table,CatalogSourceReader.sha256(json.writeValueAsBytes(jdbc.queryForList("SELECT * FROM "+table+" ORDER BY "+Aiu06CatalogOperatorTest.order(table)))));
        return result;
    }

    private Map<String,String> semanticProducts(JdbcTemplate jdbc,ObjectMapper json,long generation){
        var products=new TreeMap<String,String>();
        for(var row:jdbc.queryForList("SELECT body,sha256 FROM catalog_chunks WHERE generation_id=? ORDER BY number",generation)){
            byte[] body=(byte[])row.get("body");assertThat(CatalogSourceReader.sha256(body)).isEqualTo(row.get("sha256"));
            for(var product:json.readTree(body).path("products"))assertThat(products.put(product.path("product_id").asString(),CatalogSourceReader.sha256(CatalogProofVerifier.canonical(product)))).isNull();
        }
        assertThat(products).hasSize(15719);return products;
    }
}
