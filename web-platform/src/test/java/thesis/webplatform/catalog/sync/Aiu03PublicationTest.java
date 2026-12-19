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

/** Real Java core + staging SQL + authenticated loopback HTTP + Python/model proof.
 * Calls each transactional method explicitly; HTTP never runs inside SQL tx. */
@EnabledIfSystemProperty(named="aiu03.runtime",matches="true")
class Aiu03PublicationTest {
    static class MutableClock extends Clock {
        Instant value=Instant.now().plusSeconds(600);public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return value;}void advance(){value=value.plusSeconds(31);}
    }
    @Test void fifoFullProofActivationAckLostReadbackAndRollback() throws Exception {
        var ds=new DriverManagerDataSource();ds.setUrl("jdbc:mysql://localhost:3306/thesis_web_aiu_staging?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        ds.setUsername("thesis_web_aiu_staging_app");ds.setPassword(System.getenv("AIU03_WEB_APP_PASSWORD"));
        var jdbc=new JdbcTemplate(ds);assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_aiu_staging");
        assertThat(jdbc.queryForObject("SELECT @@server_uuid",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001");
        var tx=new TransactionTemplate(new JdbcTransactionManager(ds));var json=new ObjectMapper();var clock=new MutableClock();
        var reader=new CatalogProofReader(jdbc,"catalog-proof-v2");var sync=new CatalogSyncJobs(jdbc,clock,json);var pub=new CatalogPublicationJobs(jdbc,clock,json);
        var http=new CatalogSyncHttpClient("http://127.0.0.1:8001","Authorization","Bearer "+System.getenv("AIU03_SERVICE_TOKEN"));
        var initial=Path.of(System.getProperty("aiu03.fixture"));var p1=json.readTree(Files.readAllBytes(initial.resolve("proof.json")));
        String v1=p1.path("version").asString(),j1=p1.path("job_id").asString(),h1=p1.path("manifest_sha256").asString();
        long g1=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,v1);
        if(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE generation_id=?",Long.class,g1)==0)
            tx.executeWithoutResult(s->jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,phase,created_at,updated_at) VALUES(?,?,'READY','WAIT_PROOF',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",j1,g1));
        // Initial AI active already exists from the verified Python lifecycle.
        var initialActive=http.execute(v1,"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(initialActive);
        assertThat(initialActive.path("active_version").asString()).isEqualTo(v1);
        tx.execute(s->reader.verify(g1,v1,j1,h1,initialActive.path("proof")));
        if(!"DONE".equals(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,g1))){
            var c1=tx.execute(s->pub.claimDue().orElseThrow());
            assertThat((Boolean)tx.execute(s->pub.finish(c1))).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("AVAILABLE");

        var next=Path.of(System.getProperty("aiu03.candidate"));var p2=json.readTree(Files.readAllBytes(next.resolve("proof.json")));
        String v2=p2.path("version").asString(),j2=p2.path("job_id").asString(),h2=p2.path("manifest_sha256").asString();
        long g2=tx.execute(s->{try{return Aiu03FixtureSql.seed(jdbc,next);}catch(Exception e){throw new IllegalStateException(e);}});
        if(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE generation_id=?",Long.class,g2)==0)
            tx.executeWithoutResult(s->jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,phase,created_at,updated_at) VALUES(?,?,'QUEUED','MANIFEST',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",j2,g2));
        String startingPhase=jdbc.queryForObject("SELECT phase FROM catalog_sync_jobs WHERE generation_id=?",String.class,g2);
        int expectedSteps=switch(startingPhase){case "MANIFEST"->4;case "CHUNKS"->3;case "PREPARE"->2;case "STATUS","WAIT_PROOF"->1;default->throw new IllegalStateException("Unexpected resume phase");};
        // Prove earliest unresolved/unfinished freeze blocks every later job.
        tx.executeWithoutResult(s->{
            jdbc.update("UPDATE catalog_sync_jobs SET state='FAILED' WHERE generation_id=?",g2);
            assertThat(sync.claimDue()).isEmpty();assertThat(pub.claimDue()).isEmpty();
            s.setRollbackOnly();
        });
        int steps=0;
        while(!"READY".equals(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,g2))){
            assertThat(++steps).isLessThan(10);clock.advance();var c=tx.execute(s->sync.claimDue().orElseThrow());
            byte[] body=tx.execute(s->sync.requestBody(c));var response=http.execute(c.version(),c.phase(),c.chunk(),body);
            String state=null;if(!c.phase().equals("CHUNKS")){CatalogSyncHttpClient.validateStatus(response,c.version(),c.jobId(),c.manifestHash());state=response.path("state").asString();}
            if(c.phase().equals("STATUS")&&"READY".equals(state)){
                var expected=tx.execute(s->reader.verify(g2,v2,j2,h2,response.path("proof")));
                assertThat((Boolean)tx.execute(s->sync.ready(c,expected,response.path("proof")))).isTrue();
            }else{String observed=state;assertThat((Boolean)tx.execute(s->sync.progress(c,observed))).isTrue();}
        }
        assertThat(steps).isEqualTo(expectedSteps);
        int posts=0;boolean lost=false;
        for(int i=0;i<6&&!"AVAILABLE".equals(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class))||i==0;i++){
            assertThat(i).isLessThan(6);clock.advance();var c=tx.execute(s->pub.claimDue().orElseThrow());
            var response=http.execute(c.version(),c.action(),0,c.action().equals("ACTIVATE")?pub.activationBody(c):null);
            if(c.action().equals("ACTIVATE")){
                posts++; // Actual POST succeeded; deliberately discard its ACK.
                assertThat((Boolean)tx.execute(s->pub.fail(c,new CatalogSyncException("SYNC_INJECTED_ACK_LOST",true)))).isTrue();lost=true;
                assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("SWITCHING");
            }else if(response.path("active_version").asString().equals(v2)){
                assertThat(json.readTree(c.proof())).isEqualTo(response.path("proof"));
                tx.execute(s->reader.verify(g2,v2,j2,h2,response.path("proof")));
                assertThat((Boolean)tx.execute(s->pub.finish(c))).isTrue();
            }else{assertThat(response.path("active_version").asString()).isEqualTo(v1);assertThat((Boolean)tx.execute(s->pub.observedPrevious(c))).isTrue();}
        }
        assertThat(lost).isTrue();assertThat(posts).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isEqualTo(g2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
        // Actual operator rollback to old immutable generation, without SQL reset.
        var e1=tx.execute(s->reader.verify(g1,v1,j1,h1,p1));assertThat((Boolean)tx.execute(s->pub.requestRollback(g1,e1,p1))).isTrue();
        for(int i=0;i<4&&!"AVAILABLE".equals(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class));i++){
            clock.advance();var c=tx.execute(s->pub.claimDue().orElseThrow());
            var response=http.execute(c.version(),c.action(),0,c.action().equals("ACTIVATE")?pub.activationBody(c):null);
            if(c.action().equals("ACTIVATE")){CatalogSyncHttpClient.validateStatus(response,v1,j1,h1);assertThat((Boolean)tx.execute(s->pub.acknowledged(c))).isTrue();}
            else if(response.path("active_version").asString().equals(v1)){tx.execute(s->reader.verify(g1,v1,j1,h1,response.path("proof")));assertThat((Boolean)tx.execute(s->pub.finish(c))).isTrue();}
            else assertThat((Boolean)tx.execute(s->pub.observedPrevious(c))).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isEqualTo(g1);
        assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("AVAILABLE");
        var receipt=json.createObjectNode().put("status","PASS").put("layer","REAL_JAVA_CORE_STAGING_SQL_AUTH_HTTP_MINILM_FULL_PROOF")
            .put("sync_phases_this_attempt",steps).put("resumed_from",startingPhase).put("activation_posts_before_readback",posts).put("ack_loss_fault_injected",lost)
            .put("fifo_failed_head_blocks",true).put("rollback_active",v1).put("jobs_done",2)
            .put("limits","Explicit core calls and advancing fixture clock, automatic workers OFF; synthetic/public sample; no browser/chat/paid/BGE/quality or media-byte acceptance");
        Files.writeString(Path.of(System.getProperty("aiu03.receipt")),json.writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);
    }
}
