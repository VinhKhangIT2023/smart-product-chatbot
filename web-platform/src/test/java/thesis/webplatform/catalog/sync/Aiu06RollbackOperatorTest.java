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

/** Operator roundtrip through the existing publication CAS/readback protocol.
 * Never restores SQL, seeds fixtures, edits frozen bytes or bypasses drain.
 */
@EnabledIfSystemProperty(named="aiu06.rollback",matches="true")
class Aiu06RollbackOperatorTest {
    @Test void oldCpuReaderRollbackThenReturnToFullBge()throws Exception{
        Path out=Path.of("docs/verification/evidence/2026-10-28-aiu-06").toAbsolutePath().normalize();
        Path target=Path.of(System.getProperty("aiu06.rollback.receipt")).toAbsolutePath().normalize();
        assertThat(target.getParent()).isEqualTo(out);assertThat(Files.exists(target)).isFalse();
        var json=new ObjectMapper();var result=new LinkedHashMap<String,Object>();
        String single=System.getProperty("aiu06.rollback.target","");assertThat(single).isIn("","CPU","BGE");
        var targets=single.isEmpty()?List.of(Aiu06PublicationOperatorTest.PARENT,Aiu06PublicationOperatorTest.VERSION):List.of(single.equals("CPU")?Aiu06PublicationOperatorTest.PARENT:Aiu06PublicationOperatorTest.VERSION);
        result.put("utc",Instant.now().toString());result.put("layer",single.isEmpty()?"REAL_STAGING_CATALOG_V2_V3_ROLLBACK_ROUNDTRIP":"REAL_STAGING_CATALOG_ROLLBACK_STEP");
        result.put("provider_http",0);result.put("demo_writes",0);
        var steps=new ArrayList<Map<String,Object>>();result.put("steps",steps);
        try{
            var ds=new DriverManagerDataSource(Aiu06CatalogOperatorTest.URL,"thesis_web_aiu_staging_app",System.getenv("AIU06_WEB_APP_PASSWORD"));
            var jdbc=new JdbcTemplate(ds);
            assertThat(jdbc.queryForObject("SELECT CONCAT(VERSION(),'|',@@server_uuid,'|',DATABASE(),'|',CURRENT_USER())",String.class))
                .isEqualTo("8.0.46|c274c987-6628-11f1-986f-005056c00001|thesis_web_aiu_staging|thesis_web_aiu_staging_app@localhost");
            var manager=new JdbcTransactionManager(ds);var tx=new TransactionTemplate(manager);var proofTx=new TransactionTemplate(manager);
            proofTx.setReadOnly(true);proofTx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
            var publication=new CatalogPublicationJobs(jdbc,Clock.systemUTC(),json);
            var http=new CatalogSyncHttpClient("http://127.0.0.1:8001","Authorization","Bearer "+System.getenv("AIU06_SERVICE_TOKEN"));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT g.public_id FROM publication_control p JOIN catalog_generations g ON g.id=p.active_generation_id WHERE p.id=1",String.class)).isEqualTo(single.equals("BGE")?Aiu06PublicationOperatorTest.PARENT:Aiu06PublicationOperatorTest.VERSION);
            var frozenBefore=new TreeMap<String,String>();
            jdbc.query("SELECT g.public_id,m.sha256 FROM catalog_generations g JOIN catalog_manifests m ON m.generation_id=g.id ORDER BY g.id",(org.springframework.jdbc.core.RowCallbackHandler)r->frozenBefore.put(r.getString(1),r.getString(2)));
            for(String version:targets){
                var row=jdbc.queryForMap("SELECT g.id,g.manifest_hash,g.proof_json,j.public_id job FROM catalog_generations g JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE g.public_id=?",version);
                long generation=((Number)row.get("id")).longValue();String job=(String)row.get("job"),hash=(String)row.get("manifest_hash");
                var proof=json.readTree((String)row.get("proof_json"));
                String schema=version.equals(Aiu06PublicationOperatorTest.PARENT)?"catalog-proof-v2":"catalog-proof-v3";
                var reader=new CatalogProofReader(jdbc,schema);
                var expected=proofTx.execute(s->reader.verify(generation,version,job,hash,proof));
                assertThat((Boolean)tx.execute(s->publication.requestRollback(generation,expected,proof))).isTrue();
                boolean finished=false;int posts=0;
                for(int i=0;i<4&&!finished;i++){
                    var claim=tx.execute(s->publication.claimDue().orElseThrow());assertThat(claim.version()).isEqualTo(version);
                    long began=System.nanoTime();
                    try{
                        var response=http.execute(version,claim.action(),0,claim.action().equals("ACTIVATE")?publication.activationBody(claim):null);
                        if(claim.action().equals("ACTIVATE")){
                            posts++;CatalogSyncHttpClient.validateStatus(response,version,job,hash);
                            assertThat((Boolean)tx.execute(s->publication.acknowledged(claim))).isTrue();
                        }else{
                            CatalogSyncHttpClient.validateActive(response);
                            if(response.path("active_version").asString().equals(version)){
                                assertThat(proof).isEqualTo(response.path("proof"));
                                proofTx.execute(s->reader.verify(generation,version,job,hash,response.path("proof")));
                                assertThat((System.nanoTime()-began)/1e9).isLessThan(95);
                                assertThat((Boolean)tx.execute(s->publication.finish(claim))).isTrue();finished=true;
                            }else{
                                assertThat(response.path("active_version").asString()).isEqualTo(claim.previousVersion());
                                assertThat((Boolean)tx.execute(s->publication.observedPrevious(claim))).isTrue();
                            }
                        }
                        steps.add(Map.of("target",version,"phase",claim.action(),"seconds",(System.nanoTime()-began)/1e9));
                    }catch(CatalogSyncException failure){tx.executeWithoutResult(s->publication.fail(claim,failure));throw failure;}
                }
                assertThat(finished).isTrue();assertThat(posts).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isEqualTo(generation);
                assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("AVAILABLE");
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
            }
            var frozenAfter=new TreeMap<String,String>();
            jdbc.query("SELECT g.public_id,m.sha256 FROM catalog_generations g JOIN catalog_manifests m ON m.generation_id=g.id ORDER BY g.id",(org.springframework.jdbc.core.RowCallbackHandler)r->frozenAfter.put(r.getString(1),r.getString(2)));
            assertThat(frozenAfter).isEqualTo(frozenBefore);
            result.put("status","PASS");result.put("active_after",targets.get(targets.size()-1));result.put("frozen_manifest_hashes_kept",true);
        }catch(Throwable failure){result.put("status","FAIL");result.put("safe_error_type",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(target,json.writeValueAsString(result),StandardOpenOption.CREATE_NEW);}
    }
}
