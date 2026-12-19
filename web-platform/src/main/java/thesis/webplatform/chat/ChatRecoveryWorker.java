package thesis.webplatform.chat;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.*;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.chat.recovery-enabled",havingValue="true",matchIfMissing=true)
public class ChatRecoveryWorker {
    private static final Logger LOG=LoggerFactory.getLogger(ChatRecoveryWorker.class);
    private final ChatTurnService turns;
    public ChatRecoveryWorker(ChatTurnService turns){this.turns=turns;}
    @Scheduled(fixedDelay=10000)
    public void poll() {
        try {
            for(long candidate:turns.expiredCandidates(100)) {
                try {turns.recoverExpired(candidate);}
                catch(RuntimeException failure){LOG.error("Chat lease recovery failed for one candidate: code={}",safeCode(failure));}
            }
        } catch(RuntimeException failure){LOG.error("Chat lease scan failed; next scheduled scan will retry: code={}",safeCode(failure));}
    }
    private static String safeCode(RuntimeException failure){return failure instanceof ChatRequestException chat?chat.code():failure instanceof DataAccessException?"CHAT_DATABASE_UNAVAILABLE":"CHAT_RECOVERY_FAILURE";}
}
