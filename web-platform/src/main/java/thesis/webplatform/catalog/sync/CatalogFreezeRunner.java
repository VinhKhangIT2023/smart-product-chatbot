package thesis.webplatform.catalog.sync;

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

/** Explicit local freeze only; this runner never sends HTTP or publishes a generation. */
@Component
@ConditionalOnProperty(name="thesis.catalog.freeze-enabled",havingValue="true")
public class CatalogFreezeRunner implements ApplicationRunner {
    private final CatalogFreezeService freeze;
    private final ConfigurableApplicationContext context;
    private final ObjectMapper json;
    private final Clock clock;
    @Value("${thesis.catalog.freeze-generation}") private String generation;
    @Value("${thesis.catalog.freeze-report}") private String reportPath;
    public CatalogFreezeRunner(CatalogFreezeService freeze,ConfigurableApplicationContext context,ObjectMapper json,Clock clock){this.freeze=freeze;this.context=context;this.json=json;this.clock=clock;}
    @Override public void run(ApplicationArguments args) throws Exception {
        try{
            CatalogFreezeService.uuid(generation);
            Path report=Path.of(reportPath).toAbsolutePath().normalize(),evidence=Path.of("docs/verification/evidence").toRealPath();
            if(!report.getParent().toRealPath().startsWith(evidence))throw new IllegalStateException("SYNC_REPORT_TARGET_UNSAFE");
            // Reserve the report without overwriting anything before the transaction mutates business state.
            try(var output=Files.newOutputStream(report,StandardOpenOption.CREATE_NEW)){
                var receipt=new LinkedHashMap<String,Object>();receipt.put("run_at_utc",clock.instant().toString());receipt.put("scope","REAL web/MySQL freeze only; no HTTP/AI/proof/activation");
                try{receipt.put("freeze",freeze.freeze(generation));}
                catch(CatalogSyncException e){receipt.put("error_code",e.code());output.write(json.writeValueAsBytes(receipt));throw new IllegalStateException(e.code());}
                catch(DataAccessException e){receipt.put("error_code","SYNC_DATABASE_FAILURE");output.write(json.writeValueAsBytes(receipt));throw new IllegalStateException("SYNC_DATABASE_FAILURE");}
                output.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(receipt));
            }
            System.out.println("CATALOG_FROZEN_LOCAL: immutable bytes/job saved; not published; no HTTP.");
        }finally{context.close();}
    }
}
