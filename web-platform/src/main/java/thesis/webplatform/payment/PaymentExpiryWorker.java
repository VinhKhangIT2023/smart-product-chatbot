package thesis.webplatform.payment;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;

/** Independent of merchant/network configuration; each candidate commits in its own transaction. */
@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.payment.expiry-enabled",havingValue="true")
public class PaymentExpiryWorker {
    private static final Logger LOG=LoggerFactory.getLogger(PaymentExpiryWorker.class);
    private final PaymentTransitions transitions;
    public PaymentExpiryWorker(PaymentTransitions transitions){this.transitions=transitions;}
    @Scheduled(fixedDelay=10000)
    public void poll(){
        try{
            for(String reference:transitions.expiredCandidates(100)){
                try{transitions.expireReference(reference);}
                catch(RuntimeException error){LOG.warn("Payment expiry candidate failed; will retry. code=PAYMENT_EXPIRY_FAILURE");}
            }
        }catch(RuntimeException error){LOG.warn("Payment expiry scan failed; will retry. code=PAYMENT_EXPIRY_SCAN_FAILURE");}
    }
}
