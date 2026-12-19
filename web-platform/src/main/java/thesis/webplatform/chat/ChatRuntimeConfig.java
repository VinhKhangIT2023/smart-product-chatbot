package thesis.webplatform.chat;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import thesis.webplatform.chat.ai.AiChatClient;
import thesis.webplatform.chat.ai.AiChatV2Client;

@Configuration(proxyBeanMethods=false)
public class ChatRuntimeConfig {
    @Bean
    @ConditionalOnProperty(name="thesis.chat.enabled",havingValue="true")
    @ConditionalOnProperty(name="thesis.ai.protocol-version",havingValue="1",matchIfMissing=true)
    AiChatClient aiChatClient(@Value("${thesis.ai.base-url:}") String base,@Value("${thesis.ai.auth-header-name:}") String name,@Value("${thesis.ai.auth-header-value:}") String value) {
        return new AiChatClient(base,name,value);
    }
    @Bean
    @ConditionalOnProperty(name="thesis.chat.enabled",havingValue="true")
    @ConditionalOnProperty(name="thesis.ai.protocol-version",havingValue="2")
    AiChatV2Client aiChatV2Client(@Value("${thesis.ai.base-url:}") String base,@Value("${thesis.ai.auth-header-name:}") String name,
            @Value("${thesis.ai.auth-header-value:}") String value,@Value("${thesis.ai.v2.engine-epoch:}") String engine,
            @Value("${thesis.ai.v2.engine-sha256:}") String hash,@Value("${thesis.ai.v2.config-epoch:}") String config,
            @Value("${thesis.ai.v2.composition:CPU_SYNTHETIC}") String composition){
        return new AiChatV2Client(base,name,value,engine,hash,config,AiChatV2Client.Composition.valueOf(composition));
    }
}
