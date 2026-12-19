package thesis.webplatform.chat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import thesis.webplatform.chat.ai.*;
import static org.assertj.core.api.Assertions.*;

class ChatRuntimeConfigTest {
    @Test void disabledChatDoesNotRequireProviderConfigurationOrCreateAClient() {
        try(var context=new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("synthetic",Map.of("thesis.chat.enabled","false")));
            context.register(ChatRuntimeConfig.class);context.refresh();assertThat(context.getBeansOfType(AiChatClient.class)).isEmpty();
        }
    }
    @Test void explicitEnabledChatRequiresValidConfigurationWithoutExposingItsValues() {
        try(var context=new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("synthetic",Map.of("thesis.chat.enabled","true")));
            context.register(ChatRuntimeConfig.class);assertThatThrownBy(context::refresh).hasRootCauseInstanceOf(AiChatException.class).hasStackTraceContaining("AI_CONFIG_INVALID");
        }
    }
    @Test void validExplicitConfigurationCreatesTheAdapterWithoutMakingAnHttpCall() {
        try(var context=new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("synthetic",Map.of("thesis.chat.enabled","true","thesis.ai.base-url","http://127.0.0.1:1","thesis.ai.auth-header-name","X-Chat-Test","thesis.ai.auth-header-value","synthetic-not-a-runtime-secret")));
            context.register(ChatRuntimeConfig.class);context.refresh();assertThat(context.getBeansOfType(AiChatClient.class)).hasSize(1);
        }
    }
}
