package thesis.webplatform.payment;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.time.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import thesis.webplatform.checkout.*;

class PaymentAvailabilityTest {
    HttpServer server; PaymentAvailability availability; MutableClock clock;
    int status=200; String body="{\"RspCode\":\"99\",\"Message\":\"Invalid callback schema\"}"; String type="application/json";
    AtomicInteger calls=new AtomicInteger();
    AtomicInteger localCalls=new AtomicInteger();
    static class MutableClock extends Clock {
        Instant at=Instant.parse("2026-10-18T00:00:00Z");
        public Instant instant(){return at;}public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}
    }
    @BeforeEach void setup()throws Exception{
        clock=new MutableClock();server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/payments/vnpay/ipn",exchange->{
            calls.incrementAndGet();assertThat(exchange.getRequestMethod()).isEqualTo("GET");assertThat(exchange.getRequestURI().getQuery()).isNull();
            exchange.getResponseHeaders().set("Content-Type",type);exchange.getResponseHeaders().set("Location","/must-not-follow");
            byte[] bytes=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });
        server.createContext("/local",exchange->{localCalls.incrementAndGet();byte[] bytes="{\"RspCode\":\"99\",\"Message\":\"Invalid callback schema\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});server.start();
        availability=new PaymentAvailability(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/payments/vnpay/ipn"),URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/local"),clock,HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
    }
    @AfterEach void stop(){availability.close();server.stop(0);}
    @Test void exactNegativeAckProvesPathOnlyAndExpiresAfterFifteenSeconds(){
        assertThat(availability.ready()).isFalse();availability.requireReady();assertThat(availability.ready()).isTrue();
        clock.at=clock.at.plusSeconds(16);assertThat(availability.ready()).isFalse();
    }
    @Test void staticReturnInterstitialAndUpstreamUnavailableNeverPass(){
        for(String invalid:new String[]{"<html>ngrok warning</html>","{\"RspCode\":\"99\",\"Message\":\"Payment service unavailable\"}","{\"RspCode\":\"99\",\"Message\":\"Processing unavailable\"}","{\"RspCode\":\"00\",\"Message\":\"Confirm success\"}"}){
            body=invalid;assertThatThrownBy(availability::requireReady).isInstanceOfSatisfying(CheckoutRequestException.class,e->assertThat(e.code()).isEqualTo("PAYMENT_TEMPORARILY_UNAVAILABLE"));assertThat(availability.ready()).isFalse();
        }
    }
    @Test void redirectHttpFailureAndOversizedResponseAreRejected(){
        status=302;assertThat(availability.probe()).isFalse();assertThat(calls.get()).isEqualTo(1);
        status=503;assertThat(availability.probe()).isFalse();status=200;body="x".repeat(4097);assertThat(availability.probe()).isFalse();
    }
    @Test void lostCallbackBlocksPreviouslyIssuedPaymentLinkAndDoesNotReadOrMutateOrder(){
        var transitions=mock(PaymentTransitions.class);var requests=mock(VnpayPayRequest.class);
        var gateway=new VnpayGateway(transitions,requests,availability);
        gateway.requireConfigured();server.stop(0);
        assertThat(gateway.paymentUrl(new CheckoutService.OrderView("a","1","time","PENDING","WAITING_PAYMENT"),"127.0.0.1")).isNull();
        verifyNoInteractions(transitions,requests);
    }
    @Test void idlePublicProbesAreFiveMinutesApartWhileLocalLivenessRemainsFresh(){
        availability.refresh();assertThat(calls.get()).isEqualTo(1);
        for(int n=0;n<59;n++){clock.at=clock.at.plusSeconds(5);availability.refresh();assertThat(availability.ready()).isTrue();}
        assertThat(calls.get()).isEqualTo(1);assertThat(localCalls.get()).isEqualTo(60);
        clock.at=clock.at.plusSeconds(5);availability.refresh();assertThat(calls.get()).isEqualTo(2);
    }
    @Test void failedExternalProbeHasBoundedEarlyRetriesAndAdmissionStillChecksImmediately(){
        status=503;availability.refresh();assertThat(calls.get()).isEqualTo(1);assertThat(availability.ready()).isFalse();
        clock.at=clock.at.plusSeconds(5);availability.refresh();assertThat(calls.get()).isEqualTo(1);
        clock.at=clock.at.plusSeconds(25);availability.refresh();assertThat(calls.get()).isEqualTo(2);
        clock.at=clock.at.plusSeconds(30);availability.refresh();assertThat(calls.get()).isEqualTo(3);
        clock.at=clock.at.plusSeconds(30);availability.refresh();assertThat(calls.get()).isEqualTo(3);
        status=200;availability.requireReady();assertThat(calls.get()).isEqualTo(4);assertThat(availability.ready()).isTrue();
    }
}
