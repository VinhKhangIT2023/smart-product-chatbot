package thesis.webplatform.config;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class MySqlTargetGuardTest {
    private static final String OPTIONS = "?sslMode=REQUIRED&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true";

    @Test
    void testGuardAcceptsOnlyDedicatedTestSchema() {
        assertThatCode(() -> MySqlTargetGuard.checkUrl("jdbc:mysql://localhost:3306/thesis_web_test" + OPTIONS, true)).doesNotThrowAnyException();
        for (String url : new String[]{
                "jdbc:mysql://localhost:3306/thesis_web" + OPTIONS,
                "jdbc:mysql://localhost:3306/thesis_ai" + OPTIONS,
                "jdbc:mysql://remote:3306/thesis_web_test" + OPTIONS,
                "jdbc:mysql://localhost:3307/thesis_web_test" + OPTIONS,
                "jdbc:mysql://localhost:3306/thesis_web_test" + OPTIONS + "&user=root",
                "jdbc:mysql://localhost:3306/thesis_web_test" + OPTIONS.replace("REQUIRED", "DISABLED")}) {
            assertThatThrownBy(() -> MySqlTargetGuard.checkUrl(url, true)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void malformedOrCredentialBearingUrlsFailWithoutEchoingSecrets() {
        for (String url : new String[]{null, "jdbc:h2:mem:test", "jdbc:mysql://root:SECRET@localhost:3306/thesis_web" + OPTIONS,
                "jdbc:mysql://localhost:3306/thesis_web", "jdbc:mysql://localhost:3306/thesis_web" + OPTIONS + "&sslMode=DISABLED"}) {
            assertThatThrownBy(() -> MySqlTargetGuard.checkUrl(url, false))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("SECRET");
        }
    }
    @Test void stagingIsExplicitAndCannotSelectDemoOrTest(){
        assertThatCode(()->MySqlTargetGuard.checkStagingUrl("jdbc:mysql://localhost:3306/thesis_web_aiu_staging"+OPTIONS)).doesNotThrowAnyException();
        for(String db:new String[]{"thesis_web","thesis_web_test","thesis_ai_aiu_staging"})
            assertThatThrownBy(()->MySqlTargetGuard.checkStagingUrl("jdbc:mysql://localhost:3306/"+db+OPTIONS)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->MySqlTargetGuard.checkUrl("jdbc:mysql://localhost:3306/thesis_web_aiu_staging"+OPTIONS,false)).isInstanceOf(IllegalStateException.class);
    }
}
