package thesis.webplatform.catalog.sync;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.catalog.admin.CatalogGenerationWriter;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class Aiu07RehearsalCompositionTest {
    @Test void explicitCloneOperatorHasHttpClientWithoutStartingLegacyRunnerOrWorkers(){
        new ApplicationContextRunner()
            .withInitializer(c->c.getEnvironment().setActiveProfiles("aiu07-rehearsal"))
            .withPropertyValues("thesis.aiu07.operator-enabled=true","thesis.catalog.operator-enabled=false",
                "thesis.catalog.sync-worker-enabled=false","thesis.ai.base-url=http://127.0.0.1:8001",
                "thesis.ai.auth-header-name=Authorization","thesis.ai.auth-header-value=Bearer "+"a".repeat(64),
                "thesis.aiu07.parent=10000000-0000-4000-8000-000000000001","thesis.aiu07.report=fixture-not-written.json")
            .withBean(DataSource.class,()->mock(DataSource.class))
            .withBean(JdbcTemplate.class,()->mock(JdbcTemplate.class))
            .withBean(CatalogGenerationWriter.class,()->mock(CatalogGenerationWriter.class))
            .withBean(CatalogFreezeService.class,()->mock(CatalogFreezeService.class))
            .withBean(CatalogSyncJobs.class,()->mock(CatalogSyncJobs.class))
            .withBean(CatalogPublicationJobs.class,()->mock(CatalogPublicationJobs.class))
            .withBean(CatalogProofReader.class,()->mock(CatalogProofReader.class))
            .withBean(CatalogOperatorTransactions.class,()->mock(CatalogOperatorTransactions.class))
            .withBean(thesis.webplatform.pricing.FxSnapshotService.class,()->mock(thesis.webplatform.pricing.FxSnapshotService.class))
            .withBean(thesis.webplatform.pricing.FxHttpClient.class,()->mock(thesis.webplatform.pricing.FxHttpClient.class))
            .withBean(PlatformTransactionManager.class,()->mock(PlatformTransactionManager.class))
            .withBean(ObjectMapper.class,()->JsonMapper.builder().build())
            .withUserConfiguration(Aiu07RehearsalOperator.class,CatalogSyncHttpClient.class,
                CatalogOperatorRunner.class,CatalogSyncWorker.class,CatalogPublicationWorker.class)
            .run(context->{
                assertThat(context).hasNotFailed().hasSingleBean(Aiu07RehearsalOperator.class).hasSingleBean(CatalogSyncHttpClient.class);
                assertThat(context).doesNotHaveBean(CatalogOperatorRunner.class).doesNotHaveBean(CatalogSyncWorker.class).doesNotHaveBean(CatalogPublicationWorker.class);
                verifyNoInteractions(context.getBean(DataSource.class));
                var jdbc=context.getBean(JdbcTemplate.class);
                verify(jdbc).afterPropertiesSet(); // Spring bean initialization, not a SQL call.
                verifyNoMoreInteractions(jdbc);
            });
    }
}
