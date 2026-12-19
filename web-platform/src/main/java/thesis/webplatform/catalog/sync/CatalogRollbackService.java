package thesis.webplatform.catalog.sync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Local operator workflow; deliberately has no browser endpoint or scheduler. */
@Service
@ConditionalOnExpression("${thesis.catalog.sync-worker-enabled:false} or ${thesis.catalog.operator-enabled:false}")
public class CatalogRollbackService {
    private final JdbcTemplate jdbc;private final CatalogSyncHttpClient http;private final CatalogProofReader proofs;private final CatalogPublicationJobs jobs;private final ObjectMapper json;
    public CatalogRollbackService(JdbcTemplate jdbc,CatalogSyncHttpClient http,CatalogProofReader proofs,CatalogPublicationJobs jobs,ObjectMapper json){this.jdbc=jdbc;this.http=http;this.proofs=proofs;this.jobs=jobs;this.json=json;}
    public boolean request(String version){
        CatalogFreezeService.uuid(version);
        var rows=jdbc.queryForList("SELECT g.id,j.public_id job,g.manifest_hash,g.proof_json FROM catalog_generations g JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE g.public_id=? AND g.state='RETIRED' AND j.state='DONE'",version);
        if(rows.size()!=1)throw new CatalogSyncException("SYNC_ROLLBACK_TARGET_INVALID");var row=rows.get(0);String job=(String)row.get("job"),hash=(String)row.get("manifest_hash");long id=((Number)row.get("id")).longValue();
        var status=http.execute(version,"STATUS",0,null);CatalogSyncHttpClient.validateStatus(status,version,job,hash);
        if(!java.util.Set.of("READY","ACTIVE").contains(status.path("state").asString()))throw new CatalogSyncException("SYNC_ROLLBACK_TARGET_INVALID");
        var proof=status.path("proof");var expected=proofs.verify(id,version,job,hash,proof);
        if(!json.readTree((String)row.get("proof_json")).equals(proof))throw new CatalogSyncException("SYNC_ROLLBACK_TARGET_INVALID");
        return jobs.requestRollback(id,expected,proof);
    }
}
