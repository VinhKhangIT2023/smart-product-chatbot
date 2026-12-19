package thesis.webplatform.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.*;

@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.mail.worker-enabled",havingValue="true")
public class MailWorker {
    private static final Logger LOG=LoggerFactory.getLogger(MailWorker.class);
    private final EmailService email;
    private final MailTransport transport;
    public MailWorker(EmailService email,MailTransport transport) { this.email=email; this.transport=transport; }
    @Scheduled(fixedDelay=5000)
    public void poll() {
        try {
            var next=email.claimNext();
            if (next.isEmpty()) return;
            try (var mail=next.get()) { email.finish(mail,transport.send(mail)); }
        } catch (DataAccessException e) {
            // Preserve observable failure without JDBC SQL/bound token/account values. Durable lease allows recovery.
            LOG.error("Mail worker database operation failed; next poll will retry (DATABASE_UNAVAILABLE).");
        }
    }
}
