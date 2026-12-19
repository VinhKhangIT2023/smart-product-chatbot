package thesis.webplatform.payment;

import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.checkout.CheckoutRequestException;

/** Reachability is distinct from configuration and never establishes payment success. */
public final class PaymentAvailability {
    private static final Logger LOG=LoggerFactory.getLogger(PaymentAvailability.class);
    private final Clock clock;
    private final HttpClient client;
    private final URI ipn;
    private final URI localIpn;
    private final AtomicBoolean busy=new AtomicBoolean();
    private final ExecutorService executor=Executors.newSingleThreadExecutor(r->{var t=new Thread(r,"payment-readiness");t.setDaemon(true);return t;});
    private volatile Instant checked;
    private volatile boolean reachable;
    private Instant publicChecked;
    private boolean publicReachable,localReachable;
    private int publicFailures;

    public PaymentAvailability(String base,Clock clock){this(URI.create(base+"/payments/vnpay/ipn"),URI.create("http://127.0.0.1:18081/payments/vnpay/ipn"),clock,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build());}
    PaymentAvailability(URI ipn,Clock clock,HttpClient client){this(ipn,ipn,clock,client);}
    PaymentAvailability(URI ipn,URI localIpn,Clock clock,HttpClient client){this.ipn=ipn;this.localIpn=localIpn;this.clock=clock;this.client=client;}
    public boolean ready(){var at=checked;return reachable&&at!=null&&!clock.instant().isBefore(at)&&Duration.between(at,clock.instant()).compareTo(Duration.ofSeconds(15))<=0;}
    public void requireReady(){
        if(!probe())throw new CheckoutRequestException(503,"PAYMENT_TEMPORARILY_UNAVAILABLE","Thanh toán tạm chưa sẵn sàng. Chưa tạo đơn mới hoặc giữ hàng; vui lòng thử lại sau.");
    }
    @Scheduled(fixedDelay=5000)
    public void poll(){
        if(!busy.compareAndSet(false,true))return;
        try{executor.execute(()->{try{refresh();}finally{busy.set(false);}});}catch(RejectedExecutionException e){busy.set(false);}
    }
    /** Fast loopback liveness avoids spending the ngrok monthly HTTP quota at idle.
     * A recovered local pair gets a fresh public check. External failures get two
     * early retries 30s apart, then a five-minute interval. Admission always probes. */
    synchronized void refresh(){
        boolean local=acknowledged(localIpn),recovered=local&&!localReachable;
        localReachable=local;
        if(!local){publish(false);return;}
        long interval=publicReachable||publicFailures>=3?300:30;
        if(recovered||publicChecked==null||Duration.between(publicChecked,clock.instant()).compareTo(Duration.ofSeconds(interval))>=0)probe();
        else publish(publicReachable);
    }
    // Missing signature is rejected before DB access. Match the application's exact
    // negative ACK, so an ngrok interstitial/static Return or offline upstream cannot pass.
    synchronized boolean probe(){
        boolean result=acknowledged(ipn);
        publicReachable=result;publicChecked=clock.instant();publicFailures=result?0:Math.min(publicFailures+1,3);
        publish(result);return result;
    }
    private boolean acknowledged(URI endpoint){
        boolean result=false;
        try{
            var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3)).header("Accept","application/json").header("ngrok-skip-browser-warning","1").GET().build();
            var future=client.sendAsync(request,info->new LimitedBody());
            try{
                var response=future.get(4,TimeUnit.SECONDS);
                if(response.statusCode()==200&&response.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim().equalsIgnoreCase("application/json")){
                    var body=new JsonMapper().readTree(response.body());
                    result=body.isObject()&&body.size()==2&&"99".equals(body.path("RspCode").asString())&&"Invalid callback schema".equals(body.path("Message").asString());
                }
            }finally{future.cancel(true);}
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(Exception e){/* URL/exception details may contain sensitive configuration. */}
        return result;
    }
    private void publish(boolean result){
        if(checked==null||reachable!=result)LOG.info("Payment callback readiness changed ready={}",result);
        reachable=result;checked=clock.instant();
    }
    @PreDestroy public void close(){reachable=false;executor.shutdownNow();}
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return result;}
        public void onSubscribe(Flow.Subscription value){subscription=value;value.request(1);}
        public void onNext(List<ByteBuffer> buffers){
            if(bytes.size()+buffers.stream().mapToLong(ByteBuffer::remaining).sum()>4096){subscription.cancel();result.completeExceptionally(new IllegalStateException("PAYMENT_PROBE_TOO_LARGE"));return;}
            for(var buffer:buffers){byte[] data=new byte[buffer.remaining()];buffer.get(data);bytes.writeBytes(data);}subscription.request(1);
        }
        public void onError(Throwable error){result.completeExceptionally(error);}
        public void onComplete(){result.complete(bytes.toByteArray());}
    }
}
