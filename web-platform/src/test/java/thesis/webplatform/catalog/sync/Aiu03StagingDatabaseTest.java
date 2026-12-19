package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.config.MySqlTargetGuard;
import static org.assertj.core.api.Assertions.*;

/** Opt-in, exact new DB only. No dev/test credentials or Spring worker startup. */
@EnabledIfSystemProperty(named="aiu03.staging",matches="true")
class Aiu03StagingDatabaseTest {
    private static final String URL="jdbc:mysql://localhost:3306/thesis_web_aiu_staging?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    private DriverManagerDataSource source(String role){
        var ds=new DriverManagerDataSource();ds.setUrl(URL);ds.setUsername("thesis_web_aiu_staging_"+role);
        ds.setPassword(System.getenv("AIU03_WEB_"+role.toUpperCase(Locale.ROOT)+"_PASSWORD"));return ds;
    }
    @Test void migrateNewStagingAndReadActualFrozenV2ProofWithAppAccount() throws Exception {
        var migrator=source("migrator");MySqlTargetGuard.checkStagingUrl(URL);
        try(var connection=migrator.getConnection()){
            MySqlTargetGuard.checkStagingConnection(connection,"c274c987-6628-11f1-986f-005056c00001");
        }
        var flyway=Flyway.configure().dataSource(migrator).locations("classpath:db/migration").cleanDisabled(true).baselineOnMigrate(false).load();
        flyway.migrate();assertThat(flyway.info().pending()).isEmpty();
        var ds=source("app");var jdbc=new JdbcTemplate(ds);var json=new ObjectMapper();
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_aiu_staging");
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()",String.class)).isEqualTo("thesis_web_aiu_staging_app@localhost");
        var root=Path.of(System.getProperty("aiu03.fixture"));
        var proof=json.readTree(Files.readAllBytes(root.resolve("proof.json")));
        var manifest=Files.readAllBytes(root.resolve("manifest.json"));var chunk=Files.readAllBytes(root.resolve("chunk-00000.json"));
        String version=proof.path("version").asString(),job=proof.path("job_id").asString(),hash=proof.path("manifest_sha256").asString();
        var tx=new TransactionTemplate(new JdbcTransactionManager(ds));
        long generation=tx.execute(status->{
            try{return Aiu03FixtureSql.seed(jdbc,root);}catch(Exception e){throw new IllegalStateException(e);}
        });
        var reader=new CatalogProofReader(jdbc,"catalog-proof-v2");
        var expected=tx.execute(status->reader.verify(generation,version,job,hash,proof));
        assertThat(expected.count()).isEqualTo(2);assertThat(expected.products()).contains("40a03000-0000-4000-8000-000000000001");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products WHERE generation_id=?",Long.class,generation)).isEqualTo(expected.count());
        // Store verified proof; publication remains closed until runtime readback.
        tx.executeWithoutResult(status->jdbc.update("UPDATE catalog_generations SET manifest_hash=?,proof_json=?,state='READY',prepared_at=UTC_TIMESTAMP(6) WHERE id=?",hash,json.writeValueAsString(proof),generation));
        assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("BOOTSTRAP");
        try(var c=ds.getConnection();var s=c.createStatement()){
            assertThatThrownBy(()->s.execute("CREATE TABLE aiu03_must_not_create(id INT)"))
                .isInstanceOf(java.sql.SQLException.class).satisfies(e->assertThat(((java.sql.SQLException)e).getErrorCode()).isEqualTo(1142));
        }
        var receipt=json.createObjectNode().put("status","PASS").put("layer","REAL_STAGING_MYSQL_FLYWAY_JAVA_PROOF_READER")
            .put("version",version).put("count",expected.count()).put("migrations",flyway.info().applied().length)
            .put("publication","BOOTSTRAP_NOT_PUBLISHED").put("app_ddl_denied",true);
        Files.writeString(Path.of(System.getProperty("aiu03.receipt")),json.writeValueAsString(receipt),StandardOpenOption.CREATE_NEW);
    }
}
