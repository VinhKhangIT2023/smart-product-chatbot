package thesis.webplatform.pricing;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.time.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

class FxHttpClientTest {
    HttpServer server;
    java.util.concurrent.ExecutorService executor;
    URI endpoint;
    Clock clock=Clock.fixed(VndPricingTest.NOW,ZoneOffset.UTC);
    @BeforeEach void startOwnedLocalStub() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        executor=Executors.newFixedThreadPool(2);server.setExecutor(executor);
        endpoint=URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/rate");
    }
    @AfterEach void stopOnlyOwnedStub(){server.stop(0);executor.shutdownNow();}
    FxHttpClient client(Duration request,Duration whole){return new FxHttpClient(new FxResponseParser(),clock,
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build(),endpoint,request,whole);}
    @Test void boundedBodyRealLoopbackHttpAndNoDatabaseTransaction() {
        byte[] body=VndPricingTest.response("25400.123456789123",clock.instant().getEpochSecond(),clock.instant().plusSeconds(86400).getEpochSecond());
        server.createContext("/rate",exchange->{exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");exchange.sendResponseHeaders(200,body.length);try(var stream=exchange.getResponseBody()){stream.write(body);}});server.start();
        var client=client(Duration.ofSeconds(2),Duration.ofSeconds(3));
        assertThat(client.fetch().rate()).isEqualByComparingTo("25400.123456789123");
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try{assertThatThrownBy(client::fetch).isInstanceOf(IllegalStateException.class);}finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
    }
    @Test void oversizedProviderBodyCancelsWithoutUnboundedAllocationOrRawError() {
        byte[] body=new byte[FxResponseParser.MAX_BYTES+1];
        server.createContext("/rate",exchange->{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);try(var stream=exchange.getResponseBody()){stream.write(body);}});server.start();
        assertThatThrownBy(()->client(Duration.ofSeconds(2),Duration.ofSeconds(3)).fetch()).isInstanceOf(FxException.class).hasMessage("FX_RESPONSE_SIZE_INVALID");
    }
    @Test void bodyStallIsBoundedByWholeResponseDeadlineAndRateLimitHasSafeCode() {
        CountDownLatch release=new CountDownLatch(1);
        server.createContext("/rate",exchange->{exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,0);try(var stream=exchange.getResponseBody()){stream.write('{');stream.flush();try{release.await(3,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}}});server.start();
        long start=System.nanoTime();
        try{assertThatThrownBy(()->client(Duration.ofSeconds(2),Duration.ofMillis(250)).fetch()).isInstanceOf(FxException.class).hasMessage("FX_TIMEOUT");}
        finally{release.countDown();}
        assertThat(Duration.ofNanos(System.nanoTime()-start).toMillis()).isLessThan(1500);
    }
    @Test void redirectIsNotFollowedAnd429DoesNotBecomeFallbackRate() {
        server.createContext("/rate",exchange->{exchange.getResponseHeaders().set("Location","http://127.0.0.1:1/never");exchange.sendResponseHeaders(302,-1);exchange.close();});server.start();
        assertThatThrownBy(()->client(Duration.ofSeconds(2),Duration.ofSeconds(3)).fetch()).isInstanceOf(FxException.class).hasMessage("FX_HTTP_FAILURE");
        server.removeContext("/rate");server.createContext("/rate",exchange->{exchange.sendResponseHeaders(429,-1);exchange.close();});
        assertThatThrownBy(()->client(Duration.ofSeconds(2),Duration.ofSeconds(3)).fetch()).isInstanceOf(FxException.class).hasMessage("FX_RATE_LIMITED");
    }
}
