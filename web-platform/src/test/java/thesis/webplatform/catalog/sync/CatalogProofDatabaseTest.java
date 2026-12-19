package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

/** Opt-in verification against dev frozen bytes. No Spring startup or migration. */
class CatalogProofDatabaseTest {
    @Test @EnabledIfSystemProperty(named="thesis.test.database-proof",matches=".+")
    void actualFrozenSqlBytesMatchFullPythonProofInReadOnlySnapshot() throws Exception {
        var source=new DriverManagerDataSource();
        source.setUrl("jdbc:mysql://localhost:3306/thesis_web?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true");
        source.setUsername("thesis_web_app");source.setPassword(System.getenv("THESIS_PROOF_READ_PASSWORD"));
        var jdbc=new JdbcTemplate(source);var proof=new ObjectMapper().readTree(Files.readAllBytes(Path.of(System.getProperty("thesis.test.database-proof"))));
        var transaction=new TransactionTemplate(new JdbcTransactionManager(source));transaction.setReadOnly(true);transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.execute(status->{
            assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web");
            assertThat(jdbc.queryForObject("SELECT @@server_uuid",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001");
            var before=jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1");
            long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,proof.path("version").asString());
            var expected=new CatalogProofReader(jdbc).verify(generation,proof.path("version").asString(),proof.path("job_id").asString(),proof.path("manifest_sha256").asString(),proof);
            assertThat(expected.count()).isEqualTo(15714);assertThat(expected.categories()).hasSize(1332);assertThat(expected.chunks()).hasSize(37);
            assertThat(jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1")).isEqualTo(before);return null;
        });
    }
}
