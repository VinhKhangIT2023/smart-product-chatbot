package thesis.webplatform.payment;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Bounded POST querydr only; no refund commands and no application-layer HTTP retry. */
public final class VnpayQueryClient {
    public static final URI ENDPOINT=URI.create("https://sandbox.vnpayment.vn/merchant_webapi/api/transaction");
    public record Request(String requestId,String reference,String amountVnd,String originalCreateGmt7){@Override public String toString(){return "QueryRequest[redacted]";}}
    private final VnpayProtocol protocol;
    private final VnpayQueryResponseParser parser;
    private final Clock clock;
    private final HttpClient client;
    private final URI endpoint;
    private final Duration requestTimeout,wholeTimeout;
    private final String terminal;
    public VnpayQueryClient(VnpayProtocol protocol,String terminal,Clock clock){this(protocol,terminal,clock,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(),ENDPOINT,Duration.ofSeconds(15),Duration.ofSeconds(18));}
    // Package-private injection only for an owned HTTP test fixture; runtime endpoint is fixed sandbox.
    VnpayQueryClient(VnpayProtocol protocol,String terminal,Clock clock,HttpClient client,URI endpoint,Duration requestTimeout,Duration wholeTimeout){this.protocol=protocol;this.terminal=terminal;this.parser=new VnpayQueryResponseParser(protocol,terminal);this.clock=clock;this.client=client;this.endpoint=endpoint;this.requestTimeout=requestTimeout;this.wholeTimeout=wholeTimeout;}
    public VnpayQueryResponseParser.Result query(Request input){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("VNPAY_QUERY_HTTP_IN_TRANSACTION");
        if(input==null||!input.requestId().matches("[a-z0-9]{32}")||!input.reference().matches("[a-z0-9]{32}")||!input.originalCreateGmt7().matches("[0-9]{14}"))throw new VnpayQueryException("VNPAY_QUERY_REQUEST_INVALID");
        var fields=new LinkedHashMap<String,String>();fields.put("vnp_RequestId",input.requestId());fields.put("vnp_Version","2.1.0");fields.put("vnp_Command","querydr");fields.put("vnp_TmnCode",terminal);fields.put("vnp_TxnRef",input.reference());fields.put("vnp_TransactionDate",input.originalCreateGmt7());fields.put("vnp_CreateDate",clock.instant().atOffset(ZoneOffset.ofHours(7)).format(DateTimeFormatter.ofPattern("uuuuMMddHHmmss")));fields.put("vnp_IpAddr","127.0.0.1");fields.put("vnp_OrderInfo","Query don demo "+input.reference());fields.put("vnp_SecureHash",protocol.signQueryRequest(fields));
        var request=HttpRequest.newBuilder(endpoint).timeout(requestTimeout).header("Content-Type","application/json").header("Accept","application/json").POST(HttpRequest.BodyPublishers.ofString(new JsonMapper().writeValueAsString(fields))).build();
        var future=client.sendAsync(request,info->new LimitedBody());
        try{
            var response=future.get(wholeTimeout.toMillis(),TimeUnit.MILLISECONDS);
            if(response.statusCode()==429)throw new VnpayQueryException("VNPAY_QUERY_RATE_LIMITED");
            if(response.statusCode()!=200)throw new VnpayQueryException("VNPAY_QUERY_HTTP_FAILURE");
            String type=response.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim();
            if(!type.equalsIgnoreCase("application/json"))throw new VnpayQueryException("VNPAY_QUERY_CONTENT_TYPE_INVALID");
            return parser.parse(response.body(),input.reference(),input.amountVnd());
        }catch(TimeoutException error){future.cancel(true);throw new VnpayQueryException("VNPAY_QUERY_TIMEOUT");}
        catch(InterruptedException error){future.cancel(true);Thread.currentThread().interrupt();throw new VnpayQueryException("VNPAY_QUERY_INTERRUPTED");}
        catch(ExecutionException error){future.cancel(true);if(error.getCause() instanceof VnpayQueryException safe)throw safe;if(error.getCause() instanceof HttpTimeoutException)throw new VnpayQueryException("VNPAY_QUERY_TIMEOUT");throw new VnpayQueryException("VNPAY_QUERY_NETWORK_FAILURE");}
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return result;}
        public void onSubscribe(Flow.Subscription value){subscription=value;subscription.request(1);}
        public void onNext(List<ByteBuffer> buffers){long size=buffers.stream().mapToLong(ByteBuffer::remaining).sum();if(bytes.size()+size>VnpayQueryResponseParser.MAX_BYTES){subscription.cancel();result.completeExceptionally(new VnpayQueryException("VNPAY_QUERY_SIZE_INVALID"));return;}for(var buffer:buffers){byte[] data=new byte[buffer.remaining()];buffer.get(data);bytes.writeBytes(data);}subscription.request(1);}
        public void onError(Throwable error){result.completeExceptionally(error);}
        public void onComplete(){result.complete(bytes.toByteArray());}
    }
    @Override public String toString(){return "VnpayQueryClient[redacted]";}
}
