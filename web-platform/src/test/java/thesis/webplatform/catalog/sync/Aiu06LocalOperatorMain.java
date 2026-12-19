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

/** Bounded local operator without retaining Maven beside the model processes. */
public final class Aiu06LocalOperatorMain {
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("ONE_LOCAL_ACTION_REQUIRED");
        if(args[0].equals("forward")){new Aiu06PublicationOperatorTest().operateExistingCandidate();return;}
        if(args[0].equals("failure")){new Aiu06R14FailureTest().retainFailedGenerationAndOldPublication();return;}
        if(!Set.of("retry","rollback","restore").contains(args[0]))throw new IllegalArgumentException("LOCAL_ACTION_INVALID");
        var json=new ObjectMapper();var out=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
        var target=Path.of(System.getProperty("aiu06.local.receipt")).toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(out);assertThat(Files.exists(target)).isFalse();
        var result=new LinkedHashMap<String,Object>();result.put("utc",Instant.now().toString());result.put("action",args[0]);result.put("provider_http",0);result.put("demo_writes",0);
        try{
            boolean serial=Boolean.getBoolean("aiu06.serial");
            if(args[0].equals("restore")&&!serial)throw new IllegalArgumentException("SERIAL_RESTORE_ONLY");
            var grant=json.readTree(Files.readAllBytes(Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/"+(serial?"serial-profile-approval01.json":"approval15.json"))));
            assertThat(grant.path("approved").asBoolean()).isTrue();
            if(serial){assertThat(grant.path("scope").asString()).isEqualTo("AIU06_SERIAL_STAGING_PROFILE");assertThat(grant.path("paid").asBoolean()).isFalse();}
            else assertThat(grant.path("choice").asString()).isEqualTo("R15-A");
            var frozen=json.readTree(Files.readAllBytes(out.resolve("r14-generation03.json")));
            assertThat(frozen.path("generation").asString()).isEqualTo("08d78b81-9209-469e-a933-b91edf11fd13");
            var jdbc=new JdbcTemplate(new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD")));
            assertThat(jdbc.queryForObject("SELECT CONCAT(@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            var tx=new TransactionTemplate(new JdbcTransactionManager(jdbc.getDataSource()));
            var read=new TransactionTemplate(tx.getTransactionManager());read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var http=new CatalogSyncHttpClient("http://127.0.0.1:8001","Authorization","Bearer "+System.getenv("AIU06_SERVICE_TOKEN"));
            var proofs=new CatalogProofReader(jdbc,"catalog-proof-v3"){
                @Override public CatalogProofVerifier.Expected expected(long id,String version,String job,String hash){return read.execute(s->super.expected(id,version,job,hash));}
                @Override public CatalogProofVerifier.Expected verify(long id,String version,String job,String hash,JsonNode proof){return read.execute(s->super.verify(id,version,job,hash,proof));}
            };
            var sync=new CatalogSyncJobs(jdbc,Clock.systemUTC(),json);var publication=new CatalogPublicationJobs(jdbc,Clock.systemUTC(),json);
            if(args[0].equals("retry")){
                var operators=new CatalogOperatorTransactions(jdbc,Clock.systemUTC()){
                    @Override public Observation observe(Identity id,boolean recovery){return read.execute(s->super.observe(id,recovery));}
                    @Override public void retryPreparation(Observation observed){tx.executeWithoutResult(s->super.retryPreparation(observed));}
                };
                var service=new CatalogOperatorService(jdbc,http,proofs,operators,sync,publication,new CatalogRollbackService(jdbc,http,proofs,publication,json),json,null,null,null);
                long revision=jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1",Long.class);
                long jobRevision=jdbc.queryForObject("SELECT revision FROM catalog_sync_jobs WHERE public_id=?",Long.class,frozen.path("job").asString());
                var identity=new CatalogOperatorTransactions.Identity(frozen.path("generation").asString(),frozen.path("job").asString(),frozen.path("manifest_sha256").asString(),revision,jobRevision);
                var deadline=jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE public_id=?",java.sql.Timestamp.class,identity.job());
                service.retryFailed(identity);
                assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE public_id=?",String.class,identity.job())).isEqualTo("RETRY");
                assertThat(jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE public_id=?",java.sql.Timestamp.class,identity.job())).isEqualTo(deadline);
                result.put("version",identity.version());result.put("normal_retry_failed",true);result.put("deadline_preserved",true);
            }else{
                boolean restore=args[0].equals("restore");
                String version=frozen.path(restore?"generation":"parent").asString();
                assertThat(version).isEqualTo(restore?"08d78b81-9209-469e-a933-b91edf11fd13":"132633b8-f4b4-43a3-9c22-88ebb4497117");
                var row=jdbc.queryForMap("SELECT g.id,g.manifest_hash,g.proof_json,j.id sync_id,j.public_id job,j.state job_state FROM catalog_generations g JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE g.public_id=? AND g.state='RETIRED' AND j.state IN ('DONE','SWITCHING')",version);
                long id=((Number)row.get("id")).longValue();String job=(String)row.get("job"),hash=(String)row.get("manifest_hash");
                var remote=http.execute(version,"STATUS",0,null);CatalogSyncHttpClient.validateStatus(remote,version,job,hash);
                var proof=remote.path("proof");var expected=proofs.verify(id,version,job,hash,proof);assertThat(json.readTree((String)row.get("proof_json"))).isEqualTo(proof);
                if(row.get("job_state").equals("DONE"))assertThat((Boolean)tx.execute(s->publication.requestRollback(id,expected,proof))).isTrue();
                else{
                    // Resume an interrupted operator only through the same
                    // durable switch and naturally expired lease. No reset.
                    var pending=jdbc.queryForMap("SELECT state,switching_job_id FROM publication_control WHERE id=1");
                    assertThat(pending.get("state")).isEqualTo("SWITCHING");assertThat(pending.get("switching_job_id")).isEqualTo(row.get("sync_id"));
                    result.put("resumed_existing_switch",true);
                }
                boolean finished=false;
                for(int n=0;n<4&&!finished;n++){
                    var claim=tx.execute(s->publication.claimDue().orElseThrow());assertThat(claim.version()).isEqualTo(version);
                    var response=http.execute(version,claim.action(),0,claim.action().equals("ACTIVATE")?publication.activationBody(claim):null);
                    if(claim.action().equals("ACTIVATE")){
                        CatalogSyncHttpClient.validateStatus(response,version,job,hash);assertThat((Boolean)tx.execute(s->publication.acknowledged(claim))).isTrue();
                    }else{
                        CatalogSyncHttpClient.validateActive(response);
                        if(response.path("active_version").asString().equals(version)){
                            assertThat(json.readTree(claim.proof())).isEqualTo(response.path("proof"));
                            proofs.verify(id,version,job,hash,response.path("proof"));assertThat((Boolean)tx.execute(s->publication.finish(claim))).isTrue();finished=true;
                        }else{
                            // A new switch first reconciles GET /active before
                            // its first POST, exactly as the standard worker.
                            assertThat(response.path("active_version").asString()).isEqualTo(claim.previousVersion());
                            assertThat(response.path("manifest_sha256").asString()).isEqualTo(claim.previousHash());
                            assertThat(response.path("proof")).isEqualTo(json.readTree(claim.previousProof()));
                            assertThat((Boolean)tx.execute(s->publication.observedPrevious(claim))).isTrue();
                        }
                    }
                }
                assertThat(finished).isTrue();result.put("restored_parent",version);result.put("normal_publication_rollback",true);
            }
            result.put("status","PASS");
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }
}
