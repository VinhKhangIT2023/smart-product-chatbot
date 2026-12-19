package thesis.webplatform.catalog.sync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.*;

@Component
@ConditionalOnProperty(name="thesis.catalog.sync-worker-enabled",havingValue="true")
public class CatalogPublicationWorker {
    private final CatalogPublicationJobs jobs;private final CatalogSyncHttpClient http;private final CatalogProofReader proofs;private final ObjectMapper json;
    public CatalogPublicationWorker(CatalogPublicationJobs jobs,CatalogSyncHttpClient http,CatalogProofReader proofs,ObjectMapper json){this.jobs=jobs;this.http=http;this.proofs=proofs;this.json=json;}
    @Scheduled(fixedDelay=5000)
    public void poll(){
        var claim=jobs.claimDue();if(claim.isEmpty())return;var c=claim.get();
        try{
            var response=http.execute(c.version(),c.action(),0,c.action().equals("ACTIVATE")?jobs.activationBody(c):null);
            if(c.action().equals("ACTIVATE")){
                CatalogSyncHttpClient.validateStatus(response,c.version(),c.job(),c.hash());
                if(!"ACTIVE".equals(response.path("state").asString())||!c.version().equals(response.path("active_version").asString()))throw new CatalogSyncException("SYNC_ACTIVATION_ACK_INVALID");
                // ACK cannot open the gate. The next claim must read /active.
                jobs.acknowledged(c);return;
            }
            CatalogSyncHttpClient.validateActive(response);
            var active=response.path("active_version");
            if(active.isString()&&c.version().equals(active.asString())){
                if(!c.hash().equals(response.path("manifest_sha256").asString())||!json.readTree(c.proof()).equals(response.path("proof")))throw new CatalogSyncException("SYNC_ACTIVE_PROOF_MISMATCH");
                var expected=proofs.verify(c.generationId(),c.version(),c.job(),c.hash(),response.path("proof"));
                if(expected.fx()==null?!response.path("fx_snapshot_id").isNull():!expected.fx().equals(response.path("fx_snapshot_id").asString()))throw new CatalogSyncException("SYNC_ACTIVE_FX_MISMATCH");
                jobs.finish(c);
            }else if(c.previousId()==null&&active.isNull())jobs.observedPrevious(c);
            else if(c.previousVersion()!=null&&c.previousVersion().equals(active.asString())&&c.previousHash().equals(response.path("manifest_sha256").asString())
                    &&c.previousProof()!=null&&json.readTree(c.previousProof()).equals(response.path("proof")))jobs.observedPrevious(c);
            else throw new CatalogSyncException("SYNC_ACTIVE_POINTER_MISMATCH");
        }catch(CatalogSyncException failure){jobs.fail(c,failure);}
    }
}
