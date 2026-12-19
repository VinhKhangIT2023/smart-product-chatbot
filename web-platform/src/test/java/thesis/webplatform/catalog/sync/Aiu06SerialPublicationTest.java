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
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;

/** Explicit D6/P6/B10 operator against the existing frozen staging candidate.
 * No fixture seed, direct READY/pointer edits, fake clock or Spring workers.
 * TRANSFER stops after PREPARE; VERIFY and PUBLISH require separate calls.
 */
@EnabledIfSystemProperty(named="aiu06.publication",matches="true")
public class Aiu06SerialPublicationTest {
    public static void main(String[] args)throws Exception{new Aiu06SerialPublicationTest().operateExistingCandidate();}
    static final String VERSION=selected("generation","132633b8-f4b4-43a3-9c22-88ebb4497117");
    static final String PARENT=selected("parent","ec7f846b-68cc-4c08-9816-8ad216fddf29");
    static final String HASH=selected("manifest_sha256","5c5631d88a2e12dee3196802c921a198e3ef637c23ca5b11d0fa7db651a499f1");

    private static String selected(String field,String legacy){
        String receipt=System.getProperty("aiu06.publication.generationReceipt");if(receipt==null)throw new IllegalArgumentException("SUCCESSOR_RECEIPT_REQUIRED");
        try{
            var evidence=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
            var path=Path.of(receipt).toAbsolutePath().normalize();if(!path.getParent().equals(evidence))throw new IllegalArgumentException("SUCCESSOR_RECEIPT_OUTSIDE_EVIDENCE");
            var json=new ObjectMapper();var frozen=json.readTree(Files.readAllBytes(path));
            var grant=json.readTree(Files.readAllBytes(Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/serial420-recert-approval01.json")));
            if(!grant.path("approved").asBoolean()||!grant.path("scope").asString().equals("AIU06_SERIAL420_FREE_RECERTIFICATION")||!frozen.path("status").asString().equals("PASS_FROZEN_SUCCESSOR_NOT_PUBLISHED"))throw new IllegalArgumentException("SUCCESSOR_FROZEN_RECEIPT_REQUIRED");
            String value=frozen.path(field).asString();
            if(field.equals("manifest_sha256")){if(!value.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("SUCCESSOR_HASH_INVALID");}
            else CatalogFreezeService.uuid(value);
            return value;
        }catch(Exception failure){throw new IllegalStateException("SUCCESSOR_RECEIPT_INVALID",failure);}
    }

    @Test void operateExistingCandidate()throws Exception{
        String action=System.getProperty("aiu06.publication.action");
        assertThat(action).isIn("TRANSFER","VERIFY","PUBLISH");
        var json=new ObjectMapper();
        Path evidence=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
        Path target=Path.of(System.getProperty("aiu06.publication.receipt")).toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(evidence);assertThat(Files.exists(target)).isFalse();
        var result=new LinkedHashMap<String,Object>();result.put("action",action);result.put("utc",Instant.now().toString());
        result.put("layer","REAL_JAVA_STAGING_SQL_AUTH_HTTP_FULL_CATALOG");result.put("provider_http",0);result.put("demo_writes",0);
        var steps=new ArrayList<Map<String,Object>>();result.put("steps",steps);
        try{
            var approval=json.readTree(Files.readAllBytes(Path.of("../thesis-hub/docs/verification/evidence/2026-10-28-aiu-06/serial420-recert-approval01.json")));
            assertThat(approval.path("scope").asString()).isEqualTo("AIU06_SERIAL420_FREE_RECERTIFICATION");
            assertThat(approval.path("approved").asBoolean()).isTrue();assertThat(approval.path("provider_http").asInt()).isZero();
            var ds=new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD"));
            var jdbc=new JdbcTemplate(ds);
            assertThat(jdbc.queryForObject("SELECT CONCAT(VERSION(),'|',@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class))
                .isEqualTo("8.0.46|c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            assertThat(jdbc.queryForObject("SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history WHERE success=1",Integer.class)).isEqualTo(19);
            var manager=new JdbcTransactionManager(ds);var tx=new TransactionTemplate(manager);var clock=Clock.systemUTC();
            var proofTx=new TransactionTemplate(manager);proofTx.setReadOnly(true);
            proofTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var sync=new CatalogSyncJobs(jdbc,clock,json);var publication=new CatalogPublicationJobs(jdbc,clock,json);
            var reader=new CatalogProofReader(jdbc,"catalog-proof-v3");
            var http=new CatalogSyncHttpClient("http://127.0.0.1:8001","Authorization","Bearer "+System.getenv("AIU06_SERVICE_TOKEN"));
            long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,VERSION);
            assertThat(jdbc.queryForObject("SELECT manifest_hash FROM catalog_generations WHERE id=?",String.class,generation)).isEqualTo(HASH);
            var manifest=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,generation));
            assertThat(manifest.path("product_count").asInt()).isEqualTo(15719);
            assertThat(manifest.path("chunks").size()).isEqualTo(37);
            String job=jdbc.queryForObject("SELECT public_id FROM catalog_sync_jobs WHERE generation_id=?",String.class,generation);
            var active=http.execute(VERSION,"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(active);
            String before=active.path("active_version").asString();result.put("ai_active_before",before);
            assertThat(before).isIn(PARENT,VERSION);
            if(!action.equals("PUBLISH")){
                assertThat(before).isEqualTo(PARENT);
                assertThat(jdbc.queryForObject("SELECT g.public_id FROM publication_control p JOIN catalog_generations g ON g.id=p.active_generation_id WHERE p.id=1",String.class)).isEqualTo(PARENT);
            }
            if(action.equals("TRANSFER")){
                int count=0;
                while(!jdbc.queryForObject("SELECT phase FROM catalog_sync_jobs WHERE generation_id=?",String.class,generation).equals("STATUS")){
                    assertThat(++count).isLessThanOrEqualTo(39);
                    var claim=tx.execute(s->sync.claimDue().orElseThrow());assertThat(claim.version()).isEqualTo(VERSION);
                    long started=System.nanoTime();
                    try{
                        byte[] body=tx.execute(s->sync.requestBody(claim));
                        var response=http.execute(VERSION,claim.phase(),claim.chunk(),body);
                        String state=null;
                        if(!claim.phase().equals("CHUNKS")){
                            CatalogSyncHttpClient.validateStatus(response,VERSION,job,HASH);state=response.path("state").asString();
                            assertThat(state).isNotIn("FAILED","ACTIVE");
                        }
                        String observed=state;assertThat((Boolean)tx.execute(s->sync.progress(claim,observed))).isTrue();
                        steps.add(Map.of("phase",claim.phase(),"chunk",claim.chunk(),"seconds",(System.nanoTime()-started)/1e9));
                    }catch(CatalogSyncException failure){tx.executeWithoutResult(s->sync.fail(claim,failure));throw failure;}
                }
                assertThat(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,generation)).isNull();
                result.put("status","PASS_TRANSFER_NOT_PROOF_NOT_PUBLISHED");
            }else if(action.equals("VERIFY")){
                // Check readiness before taking a durable SQL lease; no fake
                // advance of next_attempt_at and no waiting under transaction.
                var response=http.execute(VERSION,"STATUS",0,null);
                CatalogSyncHttpClient.validateStatus(response,VERSION,job,HASH);
                assertThat(response.path("state").asString()).isEqualTo("READY");
                var claim=tx.execute(s->sync.claimDue().orElseThrow());assertThat(claim.phase()).isEqualTo("STATUS");
                assertThat(claim.version()).isEqualTo(VERSION);
                long started=System.nanoTime();
                try{
                    var expected=proofTx.execute(s->reader.verify(generation,VERSION,job,HASH,response.path("proof")));
                    double seconds=(System.nanoTime()-started)/1e9;
                    assertThat(seconds).isLessThan(95);
                    assertThat((Boolean)tx.execute(s->sync.ready(claim,expected,response.path("proof")))).isTrue();
                    result.put("full_proof_seconds",seconds);result.put("proof_schema",response.path("proof").path("proof_schema_version").asString());
                    result.put("proof_sha256",CatalogBgeProofVerifier.hash(response.path("proof")));
                    result.put("status","PASS_FULL_PROOF_READY_NOT_PUBLISHED");
                }catch(CatalogSyncException failure){tx.executeWithoutResult(s->sync.fail(claim,failure));throw failure;}
            }else{
                assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,generation)).isIn("READY","SWITCHING");
                int posts=0;boolean finished=false;
                for(int count=0;count<4&&!finished;count++){
                    var claim=tx.execute(s->publication.claimDue().orElseThrow());assertThat(claim.version()).isEqualTo(VERSION);
                    long started=System.nanoTime();
                    try{
                        var response=http.execute(VERSION,claim.action(),0,claim.action().equals("ACTIVATE")?publication.activationBody(claim):null);
                        if(claim.action().equals("ACTIVATE")){
                            posts++;CatalogSyncHttpClient.validateStatus(response,VERSION,job,HASH);
                            assertThat((Boolean)tx.execute(s->publication.acknowledged(claim))).isTrue();
                        }else{
                            CatalogSyncHttpClient.validateActive(response);
                            if(response.path("active_version").asString().equals(VERSION)){
                                assertThat(json.readTree(claim.proof())).isEqualTo(response.path("proof"));
                                proofTx.execute(s->reader.verify(generation,VERSION,job,HASH,response.path("proof")));
                                assertThat((System.nanoTime()-started)/1e9).isLessThan(95);
                                assertThat((Boolean)tx.execute(s->publication.finish(claim))).isTrue();finished=true;
                            }else{
                                assertThat(response.path("active_version").asString()).isEqualTo(PARENT);
                                assertThat((Boolean)tx.execute(s->publication.observedPrevious(claim))).isTrue();
                            }
                        }
                        steps.add(Map.of("phase",claim.action(),"seconds",(System.nanoTime()-started)/1e9));
                    }catch(CatalogSyncException failure){tx.executeWithoutResult(s->publication.fail(claim,failure));throw failure;}
                }
                assertThat(finished).isTrue();assertThat(posts).isLessThanOrEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("AVAILABLE");
                assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isEqualTo(generation);
                assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,generation)).isEqualTo("DONE");
                result.put("activation_posts",posts);result.put("status","PASS_PUBLISHED_FULL_PROOF");
            }
            var after=http.execute(VERSION,"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(after);
            result.put("ai_active_after",after.path("active_version").asString());result.put("ai_revision",after.path("revision").asLong());
            result.put("generation",VERSION);result.put("manifest_sha256",HASH);result.put("products",15719);
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }
}
