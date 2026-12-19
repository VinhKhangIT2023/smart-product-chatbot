package thesis.webplatform.payment;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class VnpayQueryClientTest {
    HttpServer server;ExecutorService executor;URI endpoint;
    final VnpayQueryResponseParserTest fixture=new VnpayQueryResponseParserTest();
    final VnpayQueryClient.Request input=new VnpayQueryClient.Request("b".repeat(32),VnpayQueryResponseParserTest.REF,"50000","20261009120000");
    @BeforeEach void start()throws Exception{server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);executor=Executors.newFixedThreadPool(2);server.setExecutor(executor);endpoint=URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/query");}
    @AfterEach void stop(){server.stop(0);executor.shutdownNow();}
    VnpayQueryClient client(Duration whole){return new VnpayQueryClient(fixture.protocol,VnpayQueryResponseParserTest.TERMINAL,Clock.fixed(Instant.parse("2026-10-09T05:01:00Z"),ZoneOffset.UTC),HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build(),endpoint,Duration.ofSeconds(2),whole);}
    @Test void signedJsonPostHasOriginalCreateAndUniqueRequestWithoutDbTransaction(){
        var captured=new AtomicReference<tools.jackson.databind.JsonNode>();var calls=new AtomicInteger();byte[] body=fixture.signed(VnpayQueryResponseParserTest.fields());
        server.createContext("/query",exchange->{calls.incrementAndGet();assertThat(exchange.getRequestMethod()).isEqualTo("POST");captured.set(new JsonMapper().readTree(exchange.getRequestBody().readAllBytes()));exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);try(var out=exchange.getResponseBody()){out.write(body);}});server.start();
        var result=client(Duration.ofSeconds(3)).query(input);assertThat(result.notification().successful()).isTrue();assertThat(captured.get().path("vnp_Command").asString()).isEqualTo("querydr");assertThat(captured.get().path("vnp_RequestId").asString()).isEqualTo(input.requestId());assertThat(captured.get().path("vnp_TransactionDate").asString()).isEqualTo("20261009120000");assertThat(captured.get().path("vnp_CreateDate").asString()).isEqualTo("20261009120100");assertThat(captured.get().path("vnp_TransactionNo").isMissingNode()).isTrue();
        TransactionSynchronizationManager.setActualTransactionActive(true);try{assertThatThrownBy(()->client(Duration.ofSeconds(3)).query(input)).hasMessage("VNPAY_QUERY_HTTP_IN_TRANSACTION");}finally{TransactionSynchronizationManager.setActualTransactionActive(false);}assertThat(calls).hasValue(1);
    }
    @Test void redirect429BadContentTypeAndInvalidSignatureNeverProducePayment(){
        server.createContext("/query",exchange->{exchange.getResponseHeaders().set("Location","http://127.0.0.1:1/never");exchange.sendResponseHeaders(302,-1);exchange.close();});server.start();
        assertThatThrownBy(()->client(Duration.ofSeconds(3)).query(input)).hasMessage("VNPAY_QUERY_HTTP_FAILURE");server.removeContext("/query");server.createContext("/query",exchange->{exchange.sendResponseHeaders(429,-1);exchange.close();});assertThatThrownBy(()->client(Duration.ofSeconds(3)).query(input)).hasMessage("VNPAY_QUERY_RATE_LIMITED");
        server.removeContext("/query");server.createContext("/query",exchange->{exchange.getResponseHeaders().set("Content-Type","text/plain");exchange.sendResponseHeaders(200,2);try(var out=exchange.getResponseBody()){out.write("{}".getBytes());}});assertThatThrownBy(()->client(Duration.ofSeconds(3)).query(input)).hasMessage("VNPAY_QUERY_CONTENT_TYPE_INVALID");
    }
    @Test void excessiveBodyIsCancelledAndCannotBecomeUnknownSuccess(){byte[] body=new byte[VnpayQueryResponseParser.MAX_BYTES+1];server.createContext("/query",exchange->{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);try(var out=exchange.getResponseBody()){out.write(body);}});server.start();assertThatThrownBy(()->client(Duration.ofSeconds(3)).query(input)).hasMessage("VNPAY_QUERY_SIZE_INVALID");}
    @Test void wholeResponseDeadlineBoundsStalledBodyAndDoesNotRetry(){var release=new CountDownLatch(1);var calls=new AtomicInteger();server.createContext("/query",exchange->{calls.incrementAndGet();exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,0);try(var out=exchange.getResponseBody()){out.write('{');out.flush();try{release.await(3,TimeUnit.SECONDS);}catch(InterruptedException error){Thread.currentThread().interrupt();}}});server.start();long start=System.nanoTime();try{assertThatThrownBy(()->client(Duration.ofMillis(250)).query(input)).hasMessage("VNPAY_QUERY_TIMEOUT");}finally{release.countDown();}assertThat(Duration.ofNanos(System.nanoTime()-start).toMillis()).isLessThan(1500);assertThat(calls).hasValue(1);}
}
