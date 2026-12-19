package thesis.webplatform.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MySqlMigrationConfigTest {
    private static final String TEST_URL = "jdbc:mysql://localhost:3306/thesis_web_test?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";

    @Test void demoProfileRejectsRehearsalUrlBeforeConnectionOrDdl() {
        var environment=new MockEnvironment();environment.setActiveProfiles("aiu07-demo");
        var strategy=new MySqlMigrationConfig().guardedMigration(environment,
            TEST_URL.replace("thesis_web_test","thesis_web_aiu07_rehearsal"),
            TEST_URL.replace("thesis_web_test","thesis_web"),"expected-instance");
        var flyway=mock(Flyway.class);
        assertThatThrownBy(()->strategy.migrate(flyway)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(flyway);
    }

    @Test void demoCannotCombineWithAnotherDatabaseProfile() {
        for(String other:new String[]{"db-test","aiu-staging","aiu07-rehearsal"}){
            var environment=new MockEnvironment();environment.setActiveProfiles("aiu07-demo",other);
            assertThatThrownBy(()->new MySqlMigrationConfig().guardedMigration(environment,TEST_URL,TEST_URL,"instance"))
                .isInstanceOf(IllegalStateException.class).hasMessage("Conflicting database profiles");
        }
    }

    @Test
    void testProfileRejectsDevUrlBeforeOpeningAConnectionOrMigrating() {
        var environment = new MockEnvironment();
        environment.setActiveProfiles("db-test");
        var strategy = new MySqlMigrationConfig().guardedMigration(environment,
                TEST_URL.replace("thesis_web_test", "thesis_web"), TEST_URL, "expected-instance");
        var flyway = mock(Flyway.class);
        assertThatThrownBy(() -> strategy.migrate(flyway)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(flyway);
    }

    @Test
    void wrongActualDatasourceCannotMigrateDespiteCorrectDeclaredUrls() throws Exception {
        var environment = new MockEnvironment();
        environment.setActiveProfiles("db-test");
        var flyway = mock(Flyway.class);
        var configuration = mock(Configuration.class);
        var datasource = mock(DataSource.class);
        var connection = mock(Connection.class);
        var metadata = mock(DatabaseMetaData.class);
        when(flyway.getConfiguration()).thenReturn(configuration);
        when(configuration.getDataSource()).thenReturn(datasource);
        when(datasource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getURL()).thenReturn(TEST_URL.replace("thesis_web_test", "thesis_web"));
        var strategy = new MySqlMigrationConfig().guardedMigration(environment, TEST_URL, TEST_URL, "expected-instance");
        assertThatThrownBy(() -> strategy.migrate(flyway)).isInstanceOf(IllegalStateException.class);
        verify(flyway, never()).migrate();
        verify(connection).close();
    }
}
