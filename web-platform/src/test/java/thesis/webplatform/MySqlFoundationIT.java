package thesis.webplatform;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;
import java.sql.SQLException;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("db-test")
class MySqlFoundationIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;

    @Test
    void verifiedServerRuntimeAndMigrationAreSeparatedAndRepeatable() throws SQLException {
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("thesis_web_test");
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).isEqualTo("thesis_web_test_app@localhost");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isIn("+00:00", "UTC");
        String cipher = jdbc.queryForObject("SHOW SESSION STATUS LIKE 'Ssl_cipher'", (row, n) -> row.getString(2));
        assertThat(cipher).isNotBlank();
        try (var connection = flyway.getConfiguration().getDataSource().getConnection();
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT CURRENT_USER()")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo("thesis_web_test_migrator@localhost");
        }
        int historyCount = jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history", Integer.class);
        flyway.validate();
        assertThat(flyway.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history", Integer.class)).isEqualTo(historyCount);
    }

    @Test
    @Transactional
    void mysqlPreservesDecimalUnicodeJsonAndMicrosecondsAndEnforcesConstraints() {
        String parent = UUID.randomUUID().toString();
        String child = UUID.randomUUID().toString();
        String label = "Nồi cơm điện 🍚 " + parent;
        BigDecimal amount = new BigDecimal("123456789012.123456789012");
        LocalDateTime time = LocalDateTime.of(2026, 10, 8, 9, 0, 0, 123456000);
        jdbc.update("INSERT INTO w02_probe_parent(id,label) VALUES (?,?)", parent, label);
        jdbc.update("INSERT INTO w02_probe_child(id,parent_id,amount,recorded_at,payload,enabled) VALUES (?,?,?,?,?,true)",
                child, parent, amount, time, "{\"label\":\"Tiếng Việt 🍚\"}");
        var row = jdbc.queryForMap("SELECT amount,recorded_at,active_parent FROM w02_probe_child WHERE id=?", child);
        assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(amount);
        assertThat(jdbc.queryForObject("SELECT label FROM w02_probe_parent WHERE id=?", String.class, parent)).isEqualTo(label);
        LocalDateTime storedTime = jdbc.queryForObject("SELECT recorded_at FROM w02_probe_child WHERE id=?", (r,n) -> r.getObject(1, LocalDateTime.class), child);
        assertThat(storedTime).isEqualTo(time);
        assertThat(row.get("active_parent")).isEqualTo(parent);
        assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.label')) FROM w02_probe_child WHERE id=?", String.class, child)).isEqualTo("Tiếng Việt 🍚");
        assertThatThrownBy(() -> jdbc.update("UPDATE w02_probe_child SET amount=0 WHERE id=?", child))
                .isInstanceOf(DataAccessException.class).satisfies(ex -> assertSqlError(ex, 3819));
        assertThatThrownBy(() -> jdbc.update("UPDATE w02_probe_child SET parent_id=? WHERE id=?", UUID.randomUUID().toString(), child))
                // Least-privilege runtime lacks REFERENCES: MySQL uses the non-detailed FK error.
                .isInstanceOf(DataAccessException.class).satisfies(ex -> assertSqlError(ex, 1216));
        assertThatThrownBy(() -> jdbc.update("INSERT INTO w02_probe_child(id,parent_id,amount,recorded_at,payload,enabled) VALUES (?,?,?,?,?,true)", UUID.randomUUID().toString(), parent, amount, time, "{}"))
                .isInstanceOf(DataAccessException.class).satisfies(ex -> assertSqlError(ex, 1062));
        // Generated unique permits more than one inactive row (NULL key), not two active rows.
        jdbc.update("INSERT INTO w02_probe_child(id,parent_id,amount,recorded_at,payload,enabled) VALUES (?,?,?,?,?,false)", UUID.randomUUID().toString(), parent, amount, time, "{}");
        jdbc.update("INSERT INTO w02_probe_child(id,parent_id,amount,recorded_at,payload,enabled) VALUES (?,?,?,?,?,false)", UUID.randomUUID().toString(), parent, amount, time, "{}");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM w02_probe_child WHERE parent_id=?", Integer.class, parent)).isEqualTo(3);
    }

    @Test
    void runtimeCannotCreateTablesOrReadDevSchema() {
        assertThatThrownBy(() -> jdbc.execute("CREATE TABLE w02_forbidden (id BIGINT PRIMARY KEY)"))
                .isInstanceOf(DataAccessException.class).satisfies(MySqlFoundationIT::assertPrivilegeDenied);
        assertThatThrownBy(() -> jdbc.queryForObject("SELECT COUNT(*) FROM thesis_web.flyway_schema_history", Integer.class))
                .isInstanceOf(DataAccessException.class).satisfies(MySqlFoundationIT::assertPrivilegeDenied);
    }

    private static void assertPrivilegeDenied(Throwable exception) {
        assertSqlError(exception, 1044, 1142);
    }

    private static void assertSqlError(Throwable exception, int... codes) {
        Throwable cause = ((DataAccessException) exception).getMostSpecificCause();
        assertThat(cause).isInstanceOf(SQLException.class);
        assertThat(codes).contains(((SQLException) cause).getErrorCode());
    }
}
