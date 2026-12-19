package thesis.webplatform.catalog.sync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.catalog.sync-worker-enabled",havingValue="true")
public class CatalogSyncWorker {
    private final CatalogSyncJobs jobs;
    private final CatalogSyncHttpClient http;
    private final CatalogProofReader proofs;
    public CatalogSyncWorker(CatalogSyncJobs jobs,CatalogSyncHttpClient http,CatalogProofReader proofs){this.jobs=jobs;this.http=http;this.proofs=proofs;}
    @Scheduled(fixedDelay=5000)
    public void poll(){
        var claim=jobs.claimDue();if(claim.isEmpty())return;var c=claim.get();
        try{
            var response=http.execute(c.version(),c.phase(),c.chunk(),jobs.requestBody(c));String state=null;
            if(!c.phase().equals("CHUNKS")){CatalogSyncHttpClient.validateStatus(response,c.version(),c.jobId(),c.manifestHash());state=response.path("state").asString();}
            if(c.phase().equals("STATUS")&&"READY".equals(state)){
                var proof=response.path("proof");
                var expected=proofs.verify(c.generationId(),c.version(),c.jobId(),c.manifestHash(),proof);
                jobs.ready(c,expected,proof);
            }else jobs.progress(c,state);
        }catch(CatalogSyncException e){jobs.fail(c,e);}
    }
}
