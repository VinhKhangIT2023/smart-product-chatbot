package thesis.webplatform.catalog.sync;

import java.math.*;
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
import tools.jackson.databind.*;
import thesis.webplatform.catalog.CatalogSourceReader;
import thesis.webplatform.config.MySqlTargetGuard;
import thesis.webplatform.media.MediaStorage;
import static org.assertj.core.api.Assertions.*;

/** D6/M6 normal freezer only: no READY/proof/pointer edits or application startup. */
@EnabledIfSystemProperty(named="aiu06.catalog",matches="true")
class Aiu06CatalogFreezeTest {
    @Test void freezeFullCatalogAndReuseExactBytes()throws Exception{
        assertThat(System.getProperty("aiu06.catalog.action")).isEqualTo("FREEZE");
        var json=new ObjectMapper();Path target=Path.of(System.getProperty("aiu06.catalog.receipt")).toAbsolutePath().normalize();
        Path evidence=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(evidence);assertThat(Files.exists(target)).isFalse();
        var result=new LinkedHashMap<String,Object>();result.put("utc",Instant.now().toString());result.put("demo_writes",0);result.put("provider_http",0);
        try{
            Path applied=Path.of(System.getProperty("aiu06.catalog.apply")).toAbsolutePath().normalize();assertThat(applied.getParent()).isEqualTo(evidence);
            var approval=json.readTree(Files.readAllBytes(Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/approval04.json")));
            assertThat(approval.path("M6").path("choice").asString()).isEqualTo("M6-A");assertThat(approval.path("M6").path("approved").asBoolean()).isTrue();
            var receipt=json.readTree(Files.readAllBytes(applied));assertThat(receipt.path("status").asString()).isEqualTo("PASS");assertThat(receipt.path("action").asString()).isEqualTo("APPLY");
            String version=receipt.path("generation").asString();CatalogFreezeService.uuid(version);
            MySqlTargetGuard.checkStagingUrl(Aiu06CatalogOperatorTest.URL);
            var ds=new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD"));
            var jdbc=new JdbcTemplate(ds);var tm=new JdbcTransactionManager(ds);var tx=new TransactionTemplate(tm);
            assertThat(jdbc.queryForObject("SELECT CONCAT(VERSION(),'|',@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class)).isEqualTo("8.0.46|c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            assertThat(jdbc.queryForObject("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1",Integer.class)).isEqualTo(19);
            var audit=new Aiu06CatalogOperatorTest();audit.jdbc=jdbc;audit.tx=tx;audit.artifactHash=receipt.path("artifact_sha256").asString();
            audit.fx=json.readTree(Files.readAllBytes(Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/fx-source01.json"))).path("snapshot");
            var before=audit.snapshot();JsonNode beforeNode=json.valueToTree(before);assertThat(beforeNode).isEqualTo(receipt.path("after"));
            long generation=jdbc.queryForObject("SELECT generation_id FROM catalog_imports WHERE artifact_sha256=?",Long.class,audit.artifactHash);
            assertThat(jdbc.queryForObject("SELECT public_id FROM catalog_generations WHERE id=?",String.class,generation)).isEqualTo(version);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_manifests WHERE generation_id=?",Long.class,generation)).isZero();
            var factory=new DefaultListableBeanFactory();
            var freezer=new CatalogFreezeService(jdbc,json,Clock.systemUTC(),tm,factory.getBeanProvider(MediaStorage.class));
            long started=System.nanoTime();var frozen=freezer.freeze(version);result.put("freeze_seconds",(System.nanoTime()-started)/1e9);
            assertThat(frozen.productCount()).isEqualTo(15719);assertThat(frozen.taxonomyCount()).isEqualTo(1335);assertThat(frozen.outcome()).isEqualTo("FROZEN_NOT_PUBLISHED");
            var manifestBody=jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,generation);
            assertThat(CatalogSourceReader.sha256(manifestBody)).isEqualTo(frozen.manifestSha256());
            var manifest=json.readTree(manifestBody);assertThat(manifest.path("parent_version").asString()).isEqualTo("ec7f846b-68cc-4c08-9816-8ad216fddf29");
            assertThat(manifest.path("fx_snapshot").path("id").asString()).isEqualTo(audit.fx.path("public_id").asString());
            var ids=new HashSet<String>();int[] counts={0,0,0};
            var omitted=Set.of("073e6fd7-f572-4b43-a3eb-2c6cab3a6035","69f552c0-869d-4a34-b3d7-55a449ad568c","79bd2732-971c-450b-ae83-14795a8c1d7a");
            var revisions=Map.of("073e6fd7-f572-4b43-a3eb-2c6cab3a6035",3L,"69f552c0-869d-4a34-b3d7-55a449ad568c",5L,"79bd2732-971c-450b-ae83-14795a8c1d7a",4L);
            jdbc.query("SELECT number,body,sha256,product_count FROM catalog_chunks WHERE generation_id=? ORDER BY number",(org.springframework.jdbc.core.RowCallbackHandler)r->{
                int number=r.getInt(1);byte[] body=r.getBytes(2);assertThat(CatalogSourceReader.sha256(body)).isEqualTo(r.getString(3));
                assertThat(manifest.path("chunks").get(number).path("sha256").asString()).isEqualTo(r.getString(3));
                var products=json.readTree(body).path("products");assertThat(products.size()).isEqualTo(r.getInt(4));
                for(var product:products){
                    String key=product.path("product_id").asString();assertThat(ids.add(key)).isTrue();
                    for(var media:product.path("media")){assertThat(media.path("url").asString()).startsWith("https://");counts[0]++;}
                    if(omitted.contains(key)){
                        assertThat(product.path("media").size()).isZero();assertThat(product.path("attributes").path("image_url").isNull()).isTrue();
                        assertThat(product.path("content_revision").asLong()).isEqualTo(revisions.get(key));counts[1]++;
                    }
                    if(key.equals("40a03000-0000-4000-8000-000000000001")){assertThat(product.path("content_revision").asLong()).isEqualTo(1);assertThat(product.path("media").size()).isZero();}
                    if(product.path("pricing_mode").asString().equals("USD_DERIVED")){
                        BigDecimal expected=new BigDecimal(product.path("source_price_usd").asString()).multiply(new BigDecimal(audit.fx.path("rate").asString())).setScale(0,RoundingMode.HALF_UP);
                        assertThat(new BigDecimal(product.path("effective_price_vnd").toString())).isEqualByComparingTo(expected);counts[2]++;
                    }else assertThat(product.path("fx_snapshot_id").isNull()).isTrue();
                }
            },generation);
            assertThat(ids).hasSize(15719);assertThat(counts).containsExactly(15714,3,15714);
            assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,generation)).isEqualTo("PREPARING");
            assertThat(jdbc.queryForObject("SELECT proof_json IS NULL FROM catalog_generations WHERE id=?",Boolean.class,generation)).isTrue();
            var after=audit.snapshot();for(String name:before.keySet())if(name.startsWith("old_")||!Set.of("catalog_generations","catalog_manifests","catalog_chunks","catalog_sync_jobs").contains(name))assertThat(after.get(name)).as(name).isEqualTo(before.get(name));
            var reused=freezer.freeze(version);assertThat(reused.outcome()).isEqualTo("REUSED_FROZEN_BYTES");assertThat(reused.manifestSha256()).isEqualTo(frozen.manifestSha256());assertThat(audit.snapshot()).isEqualTo(after);
            result.put("status","PASS");result.put("generation",version);result.put("job",frozen.jobId());result.put("manifest_sha256",frozen.manifestSha256());result.put("products",frozen.productCount());result.put("taxonomy",frozen.taxonomyCount());result.put("chunks",frozen.chunks());result.put("bytes",frozen.byteCount());
            result.put("verified_https_media",counts[0]);result.put("verified_m6_placeholder_skus",counts[1]);result.put("verified_usd_half_up_prices",counts[2]);result.put("old_rows_preserved",true);result.put("idempotent_freeze",true);
            result.put("scope","REAL_FULL_FROZEN_STAGING_CATALOG_NO_BGE_PROOF_OR_PUBLICATION");
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;
        }finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }
}
