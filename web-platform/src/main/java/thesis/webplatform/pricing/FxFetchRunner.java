package thesis.webplatform.pricing;

import java.nio.file.*;
import java.time.Clock;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Explicit local one-shot fetch; scheduler remains disabled and no generation is published. */
@Component
@ConditionalOnProperty(name="thesis.fx.fetch-enabled",havingValue="true")
public class FxFetchRunner implements ApplicationRunner {
    private final FxSnapshotService snapshots;
    private final FxHttpClient http;
    private final ConfigurableApplicationContext context;
    private final ObjectMapper json;
    private final Clock clock;
    @Value("${thesis.fx.fetch-report}") private String reportPath;
    public FxFetchRunner(FxSnapshotService snapshots,FxHttpClient http,ConfigurableApplicationContext context,ObjectMapper json,Clock clock){
        this.snapshots=snapshots;this.http=http;this.context=context;this.json=json;this.clock=clock;
    }
    @Override public void run(ApplicationArguments args) throws Exception {
        try{
            Path report=Path.of(reportPath).toAbsolutePath().normalize();
            Path evidence=Path.of("docs/verification/evidence").toRealPath();
            if(!report.getParent().toRealPath().startsWith(evidence)||Files.exists(report))throw new IllegalStateException("FX_REPORT_TARGET_UNSAFE");
            var receipt=new LinkedHashMap<String,Object>();receipt.put("run_at_utc",clock.instant().toString());receipt.put("provider_url",FxHttpClient.ENDPOINT.toString());
            var claim=snapshots.claimDue();boolean failed=false;
            if(claim.isPresent()){
                try{
                    var response=http.fetch();boolean accepted=snapshots.accept(claim.get(),response);
                    receipt.put("fetch_outcome",accepted?"FETCHED_VALIDATED":"STALE_CLAIM_REJECTED");
                    if(accepted){receipt.put("rate",response.rate().toPlainString());receipt.put("source_updated_at",response.sourceUpdatedAt().toString());receipt.put("next_update_at",response.nextUpdateAt().toString());receipt.put("fetched_at",response.fetchedAt().toString());receipt.put("time_eol_unix",response.eolUnix());receipt.put("response_sha256",response.responseHash());}
                }catch(FxException e){snapshots.fail(claim.get(),e.code());receipt.put("fetch_outcome","FETCH_FAILED");receipt.put("error_code",e.code());failed=true;}
            }else receipt.put("fetch_outcome","NOT_DUE_NO_HTTP");
            receipt.put("stage",snapshots.stageLatest().orElse(null));receipt.put("publication","UNCHANGED; no AI/proof/active pointer mutation");
            Files.writeString(report,json.writerWithDefaultPrettyPrinter().writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);
            if(failed)throw new IllegalStateException("FX_FETCH_FAILED: inspect safe receipt; respect durable next attempt time.");
            System.out.println("FX_LOCAL_COMPLETE: "+receipt.get("fetch_outcome")+"; staged only, not published.");
        }catch(DataAccessException e){throw new IllegalStateException("FX_DATABASE_FAILURE: inspect safe control before retry.");}
        finally{context.close();}
    }
}
