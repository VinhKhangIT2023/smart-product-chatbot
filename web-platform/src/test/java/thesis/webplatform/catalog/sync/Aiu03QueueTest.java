package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogSourceReader;
import static org.assertj.core.api.Assertions.*;

@EnabledIfSystemProperty(named="aiu03.staging",matches="true")
class Aiu03QueueTest {
    @Test void unfrozenAndFailedHeadCannotBeOvertakenByFrozenFollower(){
        var ds=new DriverManagerDataSource();ds.setUrl("jdbc:mysql://localhost:3306/thesis_web_aiu_staging?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        ds.setUsername("thesis_web_aiu_staging_app");ds.setPassword(System.getenv("AIU03_WEB_APP_PASSWORD"));
        var jdbc=new JdbcTemplate(ds);assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_aiu_staging");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
        var json=new ObjectMapper();var clock=Clock.systemUTC();var sync=new CatalogSyncJobs(jdbc,clock,json);var pub=new CatalogPublicationJobs(jdbc,clock,json);
        var tx=new TransactionTemplate(new JdbcTransactionManager(ds));
        tx.executeWithoutResult(status->{
            long parent=jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class);
            var ids=new ArrayList<Long>();
            for(int i=0;i<2;i++){
                String version=UUID.randomUUID().toString(),job=UUID.randomUUID().toString();
                jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,state,product_count,schema_version,created_at) VALUES(?,?,'STAGED',0,'catalog-v1',UTC_TIMESTAMP(6))",version,parent);
                long id=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);ids.add(id);
                jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'QUEUED',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",job,id);
                if(i==1){
                    var body=json.createObjectNode().put("job_id",job).putNull("parent_version").put("schema_version","catalog-v1").put("product_count",0).put("taxonomy_count",0).putNull("fx_snapshot");body.putArray("chunks");body.putArray("taxonomy");
                    byte[] bytes=json.writeValueAsBytes(body);String hash=CatalogSourceReader.sha256(bytes);
                    jdbc.update("INSERT INTO catalog_manifests(generation_id,job_public_id,sha256,body,chunk_count,taxonomy_count,frozen_at) VALUES(?,?,?,?,0,0,UTC_TIMESTAMP(6))",id,job,hash,bytes);
                }
            }
            assertThat(sync.claimDue()).isEmpty();assertThat(pub.claimDue()).isEmpty();
            jdbc.update("UPDATE catalog_sync_jobs SET state='FAILED' WHERE generation_id=?",ids.get(0));
            assertThat(sync.claimDue()).isEmpty();assertThat(pub.claimDue()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE generation_id IN (?,?) AND lease_owner IS NOT NULL",Long.class,ids.get(0),ids.get(1))).isZero();
            assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("AVAILABLE");
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state<>'DONE'",Long.class)).isZero();
    }
}
