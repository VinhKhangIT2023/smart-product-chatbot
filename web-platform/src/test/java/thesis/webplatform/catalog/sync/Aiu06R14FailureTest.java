package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

/** Observe actual failed AI state with the normal web STATUS lease/progress path. */
@EnabledIfSystemProperty(named="aiu06.r14.failure",matches="true")
class Aiu06R14FailureTest {
    @Test void retainFailedGenerationAndOldPublication()throws Exception{
        var json=new ObjectMapper();var out=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
        var target=Path.of(System.getProperty("aiu06.local.receipt",out.resolve("r14-failure-sync01.json").toString())).toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(out);assertThat(Files.exists(target)).isFalse();
        var result=new LinkedHashMap<String,Object>();result.put("utc",Instant.now().toString());result.put("provider_http",0);result.put("demo_writes",0);
        try{
            var receipt=json.readTree(Files.readAllBytes(out.resolve("r14-generation03.json")));assertThat(receipt.path("status").asString()).isEqualTo("PASS_FROZEN_R14_NOT_PUBLISHED");
            String version=receipt.path("generation").asString();
            var ai=new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://localhost:3306/thesis_ai_aiu_staging?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true","thesis_ai_aiu_staging_reader",System.getenv("AIU06_AI_READER_PASSWORD")));
            assertThat(ai.queryForObject("SELECT CONCAT(@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001|thesis_ai_aiu_staging|thesis_ai_aiu_staging_reader@localhost");
            var remote=ai.queryForMap("SELECT state,job_id,manifest_sha256 FROM ai_catalog_generations WHERE version=?",version);
            assertThat(remote.get("state")).isEqualTo("FAILED");assertThat(remote.get("job_id")).isEqualTo(receipt.path("job").asString());assertThat(remote.get("manifest_sha256")).isEqualTo(receipt.path("manifest_sha256").asString());
            var jdbc=new JdbcTemplate(new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD")));
            assertThat(jdbc.queryForObject("SELECT CONCAT(@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            var tx=new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));var sync=new CatalogSyncJobs(jdbc,Clock.systemUTC(),json);
            var claim=tx.execute(s->sync.claimDue().orElseThrow());assertThat(claim.version()).isEqualTo(version);assertThat(claim.phase()).isEqualTo("STATUS");
            assertThat((Boolean)tx.execute(s->sync.progress(claim,"FAILED"))).isTrue();
            assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE public_id=?",String.class,receipt.path("job").asString())).isEqualTo("FAILED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_generations WHERE public_id=?",Long.class,version)).isEqualTo(1);
            var publication=jdbc.queryForMap("SELECT pc.state,g.public_id FROM publication_control pc JOIN catalog_generations g ON g.id=pc.active_generation_id WHERE pc.id=1");
            assertThat(publication.get("state")).isEqualTo("AVAILABLE");assertThat(publication.get("public_id")).isEqualTo(receipt.path("parent").asString());
            result.put("generation",version);result.put("ai_state","FAILED");result.put("web_job_state","FAILED");result.put("parent_publication",publication);result.put("normal_status_progress",true);result.put("status","PASS");
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }
}
