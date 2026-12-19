package thesis.webplatform.config;

import java.nio.file.*;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Exit after the separately guarded Flyway migration, before a demo session opens. */
@Component
@Profile({"aiu07-rehearsal","aiu07-demo"})
@ConditionalOnProperty(name="thesis.aiu07.migrate-only",havingValue="true")
public class Aiu07MigrationReceipt implements ApplicationRunner {
    private final JdbcTemplate jdbc;private final ObjectMapper json;private final ConfigurableApplicationContext context;
    @Value("${thesis.aiu07.migration-report}") private String report;
    @Value("${thesis.aiu07.expected-database:thesis_web_aiu07_rehearsal}") private String database;
    public Aiu07MigrationReceipt(JdbcTemplate jdbc,ObjectMapper json,ConfigurableApplicationContext context){this.jdbc=jdbc;this.json=json;this.context=context;}
    @Override public void run(ApplicationArguments args)throws Exception{
        try{
            var schema=jdbc.queryForMap("SELECT version,checksum,success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1");
            if(!database.equals(jdbc.queryForObject("SELECT DATABASE()",String.class))||
                !"19".equals(schema.get("version"))||!Boolean.TRUE.equals(schema.get("success")))throw new IllegalStateException("AIU07_MIGRATION_RECEIPT_TARGET");
            Path root=Path.of("tmp/aiu07/operator-receipts").toAbsolutePath().normalize();Files.createDirectories(root);
            Path target=Path.of(report).toAbsolutePath().normalize();
            if(!target.getParent().toRealPath().equals(root.toRealPath()))throw new IllegalStateException("AIU07_MIGRATION_RECEIPT_SCOPE");
            try(var out=Files.newOutputStream(target,StandardOpenOption.CREATE_NEW)){
                out.write(json.writeValueAsBytes(Map.of("schema",schema,"result","MIGRATION_ONLY_NOT_PRESERVATION_OR_RUNTIME_ACCEPTANCE")));
            }
        }finally{context.close();}
    }
}
