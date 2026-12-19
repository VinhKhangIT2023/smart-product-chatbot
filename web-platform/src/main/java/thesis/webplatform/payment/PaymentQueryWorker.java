package thesis.webplatform.payment;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.*;

/** Single query per process, on a separate thread from mail/chat/expiry scheduling. */
@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.payment.reconciliation-enabled",havingValue="true")
public class PaymentQueryWorker {
    private static final Logger LOG=LoggerFactory.getLogger(PaymentQueryWorker.class);
    private final PaymentQueryJobs jobs;
    private final VnpayQueryClient client;
    private final long attemptBaseline;
    private final AtomicBoolean busy=new AtomicBoolean();
    private final ExecutorService executor=Executors.newSingleThreadExecutor(r->{var t=new Thread(r,"payment-query");t.setDaemon(true);return t;});
    public PaymentQueryWorker(PaymentQueryJobs jobs,VnpayQueryClient client,@Value("${thesis.payment.reconciliation-attempt-baseline:-1}")long attemptBaseline){
        if(attemptBaseline<0)throw new IllegalArgumentException("VNPAY_QUERY_EXPLICIT_SCOPE_REQUIRED");
        this.jobs=jobs;this.client=client;this.attemptBaseline=attemptBaseline;
    }
    @Scheduled(fixedDelay=10000)
    public void poll(){
        if(!busy.compareAndSet(false,true))return;
        try{executor.execute(()->{
            try{
                for(var candidate:jobs.candidatesAfterAttempt(attemptBaseline,10)){
                    var claim=jobs.claim(candidate);if(claim.isEmpty())continue;
                    VnpayQueryResponseParser.Result response=null;String failure=null;
                    long started=System.nanoTime();
                    try{response=client.query(claim.get().request());}
                    catch(VnpayQueryException error){failure=error.getMessage();}
                    catch(RuntimeException error){failure="VNPAY_QUERY_WORKER_FAILURE";}
                    boolean committed=jobs.finish(claim.get(),response,failure);
                    LOG.info("Payment reconciliation job={} attempt={} revision={} committed={} code={} duration_ms={}",claim.get().job(),claim.get().attempt(),claim.get().revision(),committed,failure==null?"VNPAY_QUERY_RESPONSE_VALIDATED":failure,(System.nanoTime()-started)/1_000_000);break;
                }
            }catch(RuntimeException error){LOG.warn("Payment query worker failed; lease will recover. code=VNPAY_QUERY_WORKER_FAILURE");}
            finally{busy.set(false);}
        });}catch(RejectedExecutionException error){busy.set(false);}
    }
    @PreDestroy void stop(){executor.shutdownNow();}
}
