package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;

/** One specifically approved staging recovery. No general deadline override. */
public final class Aiu06SerialRecoveryMain {
    public static void main(String[] args)throws Exception{
        if(args.length!=1||!args[0].matches("[a-z0-9-]{1,40}"))throw new IllegalArgumentException("LABEL_REQUIRED");
        var json=new ObjectMapper();var out=Path.of("docs/verification/evidence/2026-10-28-aiu-06");
        var target=out.resolve(args[0]+".json");assertThat(Files.exists(target)).isFalse();
        var approval=Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/serial-recovery-approval01.json");
        var grant=json.readTree(Files.readAllBytes(approval));
        String version="08d78b81-9209-469e-a933-b91edf11fd13",job="697a872b-e62e-4b63-b280-1cfcf8e1cb99";
        String parent="132633b8-f4b4-43a3-9c22-88ebb4497117",hash="cf752fdd6f102bc808dd03d9c6d42ead475fd1483ce248d77b728dccfd79e3e3";
        var result=new LinkedHashMap<String,Object>();result.put("utc",Instant.now().toString());result.put("provider_http",0);result.put("demo_writes",0);
        try{
            assertThat(grant.path("approved").asBoolean()).isTrue();assertThat(grant.path("scope").asString()).isEqualTo("AIU06_SERIAL_STAGING_CATALOG_RECOVERY");
            assertThat(grant.path("generation").asString()).isEqualTo(version);assertThat(grant.path("job").asString()).isEqualTo(job);
            assertThat(grant.path("manifest_sha256").asString()).isEqualTo(hash);assertThat(grant.path("new_window_seconds").asInt()).isEqualTo(7200);
            assertThat(grant.path("paid").asBoolean()).isFalse();assertThat(grant.path("demo_restart").asBoolean()).isFalse();
            var jdbc=new JdbcTemplate(new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD")));
            assertThat(jdbc.queryForObject("SELECT CONCAT(@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            var manager=new JdbcTransactionManager(jdbc.getDataSource());var tx=new TransactionTemplate(manager);var read=new TransactionTemplate(manager);
            read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var before=jdbc.queryForMap("SELECT j.*,g.public_id version,g.manifest_hash,g.parent_id FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE j.public_id=?",job);
            long id=((Number)before.get("id")).longValue(),generation=((Number)before.get("generation_id")).longValue();
            long revision=((Number)before.get("revision")).longValue();assertThat(revision).isEqualTo(grant.path("old_job_revision").asLong());
            var oldDeadline=LocalDateTime.parse(grant.path("old_deadline_utc").asString());
            assertThat(before.get("preparation_deadline_at")).isEqualTo(oldDeadline);assertThat(before.get("state")).isEqualTo("RETRY");
            assertThat(before.get("version")).isEqualTo(version);assertThat(before.get("manifest_hash")).isEqualTo(hash);
            assertThat(before.get("phase")).isEqualTo("STATUS");assertThat(before.get("lease_owner")).isNull();assertThat(before.get("lease_until")).isNull();
            var publication=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");
            assertThat(publication.get("state")).isEqualTo("AVAILABLE");assertThat(publication.get("active_generation_id")).isEqualTo(before.get("parent_id"));
            assertThat(publication.get("switching_job_id")).isNull();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)).isZero();
            var http=new CatalogSyncHttpClient("http://127.0.0.1:8001","Authorization","Bearer "+System.getenv("AIU06_SERVICE_TOKEN"));
            var active=http.execute(version,"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(active);assertThat(active.path("active_version").asString()).isEqualTo(parent);
            assertThat(CatalogBgeProofVerifier.hash(active.path("proof"))).isEqualTo("2b964c80560b00cbf10cd0904356a2b7fce82059fcfc94f3dd649f996ceba9f7");
            var reader=new CatalogProofReader(jdbc,"catalog-proof-v3");var remote=http.execute(version,"STATUS",0,null);
            CatalogSyncHttpClient.validateStatus(remote,version,job,hash);assertThat(remote.path("state").asString()).isEqualTo("READY");
            var proof=remote.path("proof");assertThat(CatalogBgeProofVerifier.isSerial(proof.path("reranker"))).isTrue();
            assertThat(CatalogBgeProofVerifier.hash(proof)).isEqualTo(grant.path("proof_sha256").asString());
            var manifest=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,generation));
            var fx=manifest.path("fx_snapshot");assertThat(fx.isObject()).isTrue();assertThat(fx.path("max_age_hours").asInt()).isEqualTo(72);
            Instant source=Instant.parse(fx.path("source_updated_at").asString()),fetched=Instant.parse(fx.path("fetched_at").asString());
            Instant fxNow=Instant.now();assertThat(source).isBeforeOrEqualTo(fetched);assertThat(fetched).isBeforeOrEqualTo(fxNow);
            assertThat(Duration.between(source,fxNow)).isBetween(Duration.ZERO,Duration.ofHours(72));
            assertThat(source.plus(Duration.ofHours(72))).isAfter(fxNow.plusSeconds(7200));
            result.put("fx_source_utc",source.toString());result.put("fx_expires_utc",source.plus(Duration.ofHours(72)).toString());
            long began=System.nanoTime();var expected=read.execute(s->reader.verify(generation,version,job,hash,proof));
            assertThat(expected.count()).isEqualTo(15719);result.put("full_proof_seconds",(System.nanoTime()-began)/1e9);
            var base=active.path("proof").deepCopy().asObject();base.remove("reranker");base.remove("base_retrieval_proof_sha256");base.put("proof_schema_version","catalog-proof-v2");
            assertThat(CatalogBgeProofVerifier.hash(base)).isEqualTo(active.path("proof").path("base_retrieval_proof_sha256").asString());
            var parentRow=jdbc.queryForMap("SELECT g.id,g.manifest_hash,j.public_id job FROM catalog_generations g JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE g.public_id=?",parent);
            read.execute(s->new CatalogProofReader(jdbc,"catalog-proof-v2").verify(((Number)parentRow.get("id")).longValue(),parent,(String)parentRow.get("job"),(String)parentRow.get("manifest_hash"),base));
            var again=http.execute(version,"ACTIVE",0,null);assertThat(again).isEqualTo(active);
            LocalDateTime now=LocalDateTime.ofInstant(Instant.now(),ZoneOffset.UTC),deadline=now.plusSeconds(7200);
            String approvalHash=thesis.webplatform.catalog.CatalogSourceReader.sha256(Files.readAllBytes(approval));
            assertThat((Integer)tx.execute(s->{
                var p=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1 FOR UPDATE");assertThat(p).isEqualTo(publication);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)).isZero();
                assertThat(jdbc.queryForObject("SELECT id FROM catalog_sync_jobs WHERE state<>'DONE' ORDER BY id LIMIT 1 FOR UPDATE",Long.class)).isEqualTo(id);
                return jdbc.update("UPDATE catalog_sync_jobs SET preparation_deadline_at=?,revision=revision+1,updated_at=? WHERE id=? AND revision=? AND state='RETRY' AND phase='STATUS' AND preparation_deadline_at=? AND lease_owner IS NULL AND lease_until IS NULL AND activation_requested=FALSE",deadline,now,id,revision,oldDeadline);
            })).isEqualTo(1);
            result.put("status","PASS_NEW_EXPLICIT_RECOVERY_WINDOW");result.put("generation",version);result.put("job",job);result.put("old_deadline_utc",oldDeadline.toString());
            result.put("new_deadline_utc",deadline.toString());result.put("old_revision",revision);result.put("new_revision",revision+1);result.put("approval_sha256",approvalHash);
            result.put("proof_sha256",grant.path("proof_sha256").asString());result.put("old_attempts_and_catalog_preserved",true);
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }
}
