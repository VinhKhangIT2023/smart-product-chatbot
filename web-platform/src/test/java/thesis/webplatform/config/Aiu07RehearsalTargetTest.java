package thesis.webplatform.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.flywaydb.core.Flyway;

class Aiu07RehearsalTargetTest {
    static final String OPTIONS="?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";
    @Test void rehearsalCannotSelectDemoStagingTestOrUnsafeTls(){
        String url="jdbc:mysql://localhost:3306/thesis_web_aiu07_rehearsal"+OPTIONS;
        assertThatCode(()->MySqlTargetGuard.checkRehearsalUrl(url)).doesNotThrowAnyException();
        for(String db:new String[]{"thesis_web","thesis_web_test","thesis_web_aiu_staging","thesis_ai_aiu07_rehearsal"})
            assertThatThrownBy(()->MySqlTargetGuard.checkRehearsalUrl("jdbc:mysql://localhost:3306/"+db+OPTIONS)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->MySqlTargetGuard.checkUrl(url,false)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->MySqlTargetGuard.checkStagingUrl(url)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->MySqlTargetGuard.checkRehearsalUrl(url.replace("REQUIRED","DISABLED"))).isInstanceOf(IllegalStateException.class);
    }
    @Test void rehearsalMigrationCannotOpenDemoAndProfilesCannotBeCombined(){
        var env=new MockEnvironment();env.setActiveProfiles("aiu07-rehearsal");
        var strategy=new MySqlMigrationConfig().guardedMigration(env,"jdbc:mysql://localhost:3306/thesis_web"+OPTIONS,
            "jdbc:mysql://localhost:3306/thesis_web_aiu07_rehearsal"+OPTIONS,"fixture-instance");
        var flyway=mock(Flyway.class);
        assertThatThrownBy(()->strategy.migrate(flyway)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(flyway);
        for(String other:new String[]{"db-test","aiu-staging"}){
            env.setActiveProfiles("aiu07-rehearsal",other);
            assertThatThrownBy(()->new MySqlMigrationConfig().guardedMigration(env,"unused","unused","unused")).isInstanceOf(IllegalStateException.class);
        }
    }
}
