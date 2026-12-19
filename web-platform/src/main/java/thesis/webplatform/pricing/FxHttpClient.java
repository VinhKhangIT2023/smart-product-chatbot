package thesis.webplatform.pricing;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.List;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
public final class FxHttpClient {
    public static final URI ENDPOINT=URI.create("https://open.er-api.com/v6/latest/USD");
    private final FxResponseParser parser;
    private final Clock clock;
    private final HttpClient client;
    private final URI endpoint;
    private final Duration requestTimeout,wholeTimeout;
    @Autowired
    public FxHttpClient(FxResponseParser parser,Clock clock) {
        this(parser,clock,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build(),ENDPOINT,Duration.ofSeconds(15),Duration.ofSeconds(18));
    }
    // Test-only injection of an owned loopback HTTP fixture. Production has no configurable/user-supplied endpoint.
    FxHttpClient(FxResponseParser parser,Clock clock,HttpClient client,URI endpoint,Duration requestTimeout,Duration wholeTimeout) {
        this.parser=parser;this.clock=clock;this.client=client;this.endpoint=endpoint;
        this.requestTimeout=requestTimeout;this.wholeTimeout=wholeTimeout;
    }
    public FxResponseParser.Fetched fetch() {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("FX HTTP must run outside database transaction.");
        var request=HttpRequest.newBuilder(endpoint).timeout(requestTimeout).header("Accept","application/json").GET().build();
        var future=client.sendAsync(request,info->new LimitedBody());
        try {
            var response=future.get(wholeTimeout.toMillis(),TimeUnit.MILLISECONDS);
            if(response.statusCode()==429) throw new FxException("FX_RATE_LIMITED");
            if(response.statusCode()!=200) throw new FxException("FX_HTTP_FAILURE");
            String type=response.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim();
            if(!type.equalsIgnoreCase("application/json")) throw new FxException("FX_CONTENT_TYPE_INVALID");
            return parser.parse(response.body(),clock.instant());
        }catch(TimeoutException e){future.cancel(true);throw new FxException("FX_TIMEOUT");}
        catch(InterruptedException e){future.cancel(true);Thread.currentThread().interrupt();throw new FxException("FX_INTERRUPTED");}
        catch(ExecutionException e){
            future.cancel(true);
            Throwable cause=e.getCause();
            if(cause instanceof FxException failure) throw failure;
            if(cause instanceof HttpTimeoutException) throw new FxException("FX_TIMEOUT");
            throw new FxException("FX_NETWORK_FAILURE");
        }
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream body=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        @Override public CompletionStage<byte[]> getBody(){return result;}
        @Override public void onSubscribe(Flow.Subscription subscription){this.subscription=subscription;subscription.request(1);}
        @Override public void onNext(List<ByteBuffer> buffers){
            long size=buffers.stream().mapToLong(ByteBuffer::remaining).sum();
            if(body.size()+size>FxResponseParser.MAX_BYTES){subscription.cancel();result.completeExceptionally(new FxException("FX_RESPONSE_SIZE_INVALID"));return;}
            for(var buffer:buffers){byte[] bytes=new byte[buffer.remaining()];buffer.get(bytes);body.writeBytes(bytes);}
            subscription.request(1);
        }
        @Override public void onError(Throwable error){result.completeExceptionally(error);}
        @Override public void onComplete(){result.complete(body.toByteArray());}
    }
}
