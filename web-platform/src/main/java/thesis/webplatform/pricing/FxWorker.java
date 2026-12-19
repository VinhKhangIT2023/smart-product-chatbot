package thesis.webplatform.pricing;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.*;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.fx.worker-enabled",havingValue="true")
public class FxWorker {
    private static final Logger LOG=LoggerFactory.getLogger(FxWorker.class);
    private final FxSnapshotService snapshots;
    private final FxHttpClient http;
    public FxWorker(FxSnapshotService snapshots,FxHttpClient http){this.snapshots=snapshots;this.http=http;}
    @Scheduled(fixedDelay=60000)
    public void poll(){
        try{
            var claim=snapshots.claimDue();
            if(claim.isPresent()){
                try{snapshots.accept(claim.get(),http.fetch());}
                catch(FxException e){snapshots.fail(claim.get(),e.code());LOG.warn("FX fetch did not complete: {}",e.code());}
            }
            snapshots.stageLatest();
        }catch(DataAccessException e){LOG.error("FX worker database operation failed (DATABASE_UNAVAILABLE); durable control will recover.");}
    }
}
