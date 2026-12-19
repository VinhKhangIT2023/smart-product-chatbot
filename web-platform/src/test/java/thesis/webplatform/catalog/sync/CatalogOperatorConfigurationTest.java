package thesis.webplatform.catalog.sync;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CatalogOperatorConfigurationTest {
    private final ApplicationContextRunner context=new ApplicationContextRunner()
        .withUserConfiguration(CatalogSyncHttpClient.class,CatalogSyncWorker.class,CatalogPublicationWorker.class,CatalogRollbackService.class)
        .withBean(CatalogSyncJobs.class,()->mock(CatalogSyncJobs.class))
        .withBean(CatalogPublicationJobs.class,()->mock(CatalogPublicationJobs.class))
        .withBean(CatalogProofReader.class,()->mock(CatalogProofReader.class))
        .withBean(JdbcTemplate.class,()->mock(JdbcTemplate.class))
        .withBean(tools.jackson.databind.ObjectMapper.class,JsonMapper::new)
        .withPropertyValues("thesis.ai.base-url=http://127.0.0.1:8000","thesis.ai.auth-header-name=Authorization","thesis.ai.auth-header-value=Bearer TEST_ONLY_NOT_A_SECRET");
    @Test void defaultDoesNotCreateClientOrSchedulers(){context.run(c->{assertThat(c).hasNotFailed().doesNotHaveBean(CatalogSyncHttpClient.class).doesNotHaveBean(CatalogSyncWorker.class).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);});}
    @Test void explicitOperatorHasClientAndRollbackButNoBackgroundScheduling(){context.withPropertyValues("thesis.catalog.operator-enabled=true").run(c->{assertThat(c).hasNotFailed().hasSingleBean(CatalogSyncHttpClient.class).hasSingleBean(CatalogRollbackService.class).doesNotHaveBean(CatalogSyncWorker.class).doesNotHaveBean(CatalogPublicationWorker.class).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);});}
    @Test void originalWorkerConfigurationStillEnablesScheduling(){context.withPropertyValues("thesis.catalog.sync-worker-enabled=true").run(c->{assertThat(c).hasNotFailed().hasSingleBean(CatalogSyncHttpClient.class).hasSingleBean(CatalogSyncWorker.class).hasSingleBean(CatalogPublicationWorker.class).hasSingleBean(ScheduledAnnotationBeanPostProcessor.class);});}
}
