package thesis.webplatform;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.*;
import thesis.webplatform.catalog.sync.*;
import thesis.webplatform.config.MySqlTargetGuard;
import static org.assertj.core.api.Assertions.*;

/** Explicit real HTTP/model/storage test. Retains the isolated test snapshot; never resets an AI pointer. */
@SpringBootTest
@ActiveProfiles("db-test")
@EnabledIfSystemProperty(named="thesis.m1.real",matches="true")
class CatalogOperatorRealIT {
    @Autowired JdbcTemplate jdbc;@Autowired CatalogProofReader proofs;@Autowired ObjectMapper json;
    @Autowired CatalogOperatorTransactions operators;@Autowired CatalogSyncJobs sync;
    @Autowired CatalogPublicationJobs publication;@Autowired PlatformTransactionManager manager;
    private static final String VERSION="03122b48-d778-4b52-bb51-e8b724cd0dc7";
    private static final String JOB="716f6350-5602-4777-89f2-245058fc6703";
    private void insert(String table,List<Map<String,Object>> rows){
        if(rows.isEmpty())return;var names=new ArrayList<>(rows.get(0).keySet());
        String sql="INSERT INTO "+table+" ("+String.join(",",names)+") VALUES ("+String.join(",",Collections.nCopies(names.size(),"?"))+")";
        for(int offset=0;offset<rows.size();offset+=100){var batch=rows.subList(offset,Math.min(offset+100,rows.size()));
            jdbc.batchUpdate(sql,new BatchPreparedStatementSetter(){public int getBatchSize(){return batch.size();}public void setValues(PreparedStatement statement,int index)throws SQLException{for(int n=0;n<names.size();n++)statement.setObject(n+1,batch.get(index).get(names.get(n)));}});
        }
    }
    private Map<String,Object> sourceState(JdbcTemplate source){
        var result=new LinkedHashMap<String,Object>();result.put("publication",source.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1"));
        result.put("jobs",source.queryForList("SELECT id,public_id,generation_id,state,phase,revision,attempts,preparation_deadline_at FROM catalog_sync_jobs ORDER BY id"));
        result.put("inventory",source.queryForMap("SELECT COUNT(*) rows_count,SUM(on_hand) on_hand,SUM(reserved) reserved,SUM(stock_version) stock_version FROM inventory"));return result;
    }
    @Test void realActiveProofRecoversAckLostFixtureAndPublishesOnlyTestThenReadbackPersists()throws Exception{
        Path receipt=Path.of("docs/verification/evidence/2026-10-14-M1/real-recovery01.json");Files.createDirectories(receipt.getParent());assertThat(Files.exists(receipt)).as("retain previous evidence").isFalse();
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        for(String table:List.of("products","product_revisions","inventory","product_media","categories","fx_snapshots","generation_products","generation_categories","catalog_imports","catalog_generations","catalog_sync_jobs","catalog_manifests","catalog_chunks","orders","chat_turns","media_assets"))assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class)).as("isolated empty test target: "+table).isZero();
        assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();
        var http=new CatalogSyncHttpClient("http://127.0.0.1:8000","Authorization",System.getenv("THESIS_AI_AUTH_HEADER_VALUE"));
        var remote=http.execute(VERSION,"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(remote);assertThat(remote.path("active_version").asString()).isEqualTo(VERSION);assertThat(remote.path("proof").path("job_id").asString()).isEqualTo(JOB);
        String hash=remote.path("manifest_sha256").asString();var proof=remote.path("proof");long generation;
        String url="jdbc:mysql://localhost:3306/thesis_web?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";MySqlTargetGuard.checkUrl(url,false);
        Map<String,Object> before;
        try(var connection=DriverManager.getConnection(url,"thesis_web_app",System.getenv("THESIS_M1_DEV_READ_PASSWORD"))){
            connection.setReadOnly(true);connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setAutoCommit(false);
            var source=new JdbcTemplate(new SingleConnectionDataSource(connection,true));
            assertThat(source.queryForObject("SELECT @@server_uuid",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001");assertThat(source.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web");
            before=sourceState(source);var g=source.queryForMap("SELECT * FROM catalog_generations WHERE public_id=?",VERSION);generation=((Number)g.get("id")).longValue();assertThat(g.get("parent_id")).isNull();
            var manifest=source.queryForMap("SELECT * FROM catalog_manifests WHERE generation_id=?",generation);assertThat(manifest.get("sha256")).isEqualTo(hash);assertThat(manifest.get("job_public_id")).isEqualTo(JOB);
            var test=new TransactionTemplate(manager);test.setIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ);
            test.executeWithoutResult(transaction->{
                insert("categories",source.queryForList("SELECT c.* FROM categories c JOIN generation_categories gc ON gc.category_id=c.id WHERE gc.generation_id=? ORDER BY c.id",generation));
                var products=source.queryForList("SELECT p.* FROM products p JOIN generation_products gp ON gp.product_id=p.id WHERE gp.generation_id=? ORDER BY p.id",generation);
                for(var p:products){assertThat(p.get("source")).isEqualTo("DATASET1");assertThat(p.get("created_by")).isNull();p.put("desired_revision_id",null);}insert("products",products);
                var revisions=source.queryForList("SELECT r.* FROM product_revisions r JOIN generation_products gp ON gp.revision_id=r.id WHERE gp.generation_id=? ORDER BY r.id",generation);for(var r:revisions)assertThat(r.get("actor_id")).isNull();insert("product_revisions",revisions);
                jdbc.update("UPDATE products p JOIN product_revisions r ON r.product_id=p.id SET p.desired_revision_id=r.id");
                insert("inventory",source.queryForList("SELECT i.* FROM inventory i JOIN generation_products gp ON gp.product_id=i.product_id WHERE gp.generation_id=? ORDER BY i.product_id",generation));
                var media=source.queryForList("SELECT pm.* FROM product_media pm JOIN generation_products gp ON gp.revision_id=pm.revision_id WHERE gp.generation_id=? ORDER BY pm.id",generation);for(var m:media)assertThat(m.get("asset_id")).isNull();insert("product_media",media);
                if(g.get("fx_snapshot_id")!=null)insert("fx_snapshots",source.queryForList("SELECT * FROM fx_snapshots WHERE id=?",g.get("fx_snapshot_id")));
                insert("catalog_generations",List.of(g));insert("generation_products",source.queryForList("SELECT * FROM generation_products WHERE generation_id=? ORDER BY id",generation));insert("generation_categories",source.queryForList("SELECT * FROM generation_categories WHERE generation_id=? ORDER BY category_id",generation));
                insert("catalog_manifests",List.of(manifest));
                for(int number:source.queryForList("SELECT number FROM catalog_chunks WHERE generation_id=? ORDER BY number",Integer.class,generation))insert("catalog_chunks",source.queryForList("SELECT * FROM catalog_chunks WHERE generation_id=? AND number=?",generation,number));
                var job=source.queryForMap("SELECT * FROM catalog_sync_jobs WHERE generation_id=?",generation);assertThat(job.get("public_id")).isEqualTo(JOB);
                // Explicit ACK-lost ERROR fault fixture, using real frozen bytes and real server proof, not fake READY.
                job.put("state","FAILED");job.put("phase","WAIT_PROOF");job.put("attempts",5);job.put("error_code","SYNC_M1_ACK_LOST_FIXTURE");job.put("lease_owner",null);job.put("lease_until",null);job.put("next_attempt_at",null);job.put("activation_requested",true);insert("catalog_sync_jobs",List.of(job));
                proofs.verify(generation,VERSION,JOB,hash,proof);
                jdbc.update("UPDATE catalog_generations SET state='READY',proof_json=?,prepared_at=UTC_TIMESTAMP(6) WHERE id=?",json.writeValueAsString(proof),generation);
                jdbc.update("UPDATE publication_control SET state='ERROR',switching_job_id=?,revision=revision+1 WHERE id=1",job.get("id"));
            });
            assertThat(sourceState(source)).isEqualTo(before);connection.rollback();
        }
        var row=jdbc.queryForMap("SELECT revision FROM catalog_sync_jobs WHERE public_id=?",JOB);long control=jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1",Long.class);
        var identity=new CatalogOperatorTransactions.Identity(VERSION,JOB,hash,control,((Number)row.get("revision")).longValue());
        var service=new CatalogOperatorService(jdbc,http,proofs,operators,sync,publication,new CatalogRollbackService(jdbc,http,proofs,publication,json),json,null,null,null);
        service.reconcileError(identity);assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("SWITCHING");assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();
        assertThatThrownBy(()->service.reconcileError(identity)).hasMessage("SYNC_OPERATOR_STALE_REVISION");
        service.step();assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("AVAILABLE");assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isEqualTo(generation);assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE public_id=?",String.class,JOB)).isEqualTo("DONE");
        var after=http.execute(VERSION,"ACTIVE",0,null);assertThat(after).isEqualTo(remote);
        try(var connection=DriverManager.getConnection(url,"thesis_web_app",System.getenv("THESIS_M1_DEV_READ_PASSWORD"))){connection.setReadOnly(true);assertThat(sourceState(new JdbcTemplate(new SingleConnectionDataSource(connection,true)))).isEqualTo(before);}
        var status=service.status();assertThat(status.get("fifo_blocker")).isNull();
        var result=new LinkedHashMap<String,Object>();result.put("result","PASS");result.put("time_utc",java.time.Instant.now().toString());result.put("version",VERSION);result.put("job",JOB);result.put("manifest_sha256",hash);result.put("product_count",proof.path("product_count").asLong());result.put("taxonomy_count",proof.path("taxonomy").path("count").asLong());result.put("source_dev_state_preserved",before);result.put("test_status",status);result.put("ai_pointer_revision",remote.path("revision").asLong());result.put("ai_pointer_unchanged",true);result.put("initial_error","ACK-lost fault fixture only; genuine frozen catalog bytes, live authenticated AI proof, SQL/model/index readback");result.put("limits","M1 real recovery only. No new AI activation/prepare, customer purchase, fresh FX, dev publication, Qwen or cleanup. Test snapshot retained.");
        Files.writeString(receipt,json.writerWithDefaultPrettyPrinter().writeValueAsString(result),StandardOpenOption.CREATE_NEW);
    }
}
