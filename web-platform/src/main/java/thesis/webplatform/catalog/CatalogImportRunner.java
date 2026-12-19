package thesis.webplatform.catalog;

import java.nio.file.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name="thesis.catalog.import-enabled",havingValue="true")
public class CatalogImportRunner implements ApplicationRunner {
    private final CatalogSourceReader reader;
    private final CatalogImportService imports;
    private final ConfigurableApplicationContext context;
    private final ObjectMapper json;
    @Value("${thesis.catalog.source-path}") private String sourcePath;
    @Value("${thesis.catalog.expected-sha256}") private String expectedHash;
    @Value("${thesis.catalog.initial-stock}") private long initialStock;
    @Value("${thesis.catalog.import-report}") private String reportPath;
    public CatalogImportRunner(CatalogSourceReader reader,CatalogImportService imports,
                               ConfigurableApplicationContext context,ObjectMapper json) {
        this.reader=reader; this.imports=imports; this.context=context; this.json=json;
    }
    @Override public void run(ApplicationArguments args) throws Exception {
        Path report=Path.of(reportPath).toAbsolutePath().normalize();
        Path evidence=Path.of("docs/verification/evidence").toRealPath();
        // Resolve the parent before any DB writes and never overwrite historical evidence.
        if (!report.getParent().toRealPath().startsWith(evidence) || Files.exists(report)) {
            throw new CatalogImportException("REPORT_TARGET_NOT_SAFE",0);
        }
        var snapshot=reader.read(Path.of(sourcePath),expectedHash);
        var receipt=imports.importSnapshot(snapshot,initialStock);
        Files.writeString(report,json.writerWithDefaultPrettyPrinter().writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);
        System.out.println("CATALOG_IMPORT_COMPLETE: "+receipt.outcome()+"; rows="+receipt.recordCount());
        context.close();
    }
}
