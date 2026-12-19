package thesis.webplatform;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;
import java.net.URI;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Rollback-only SQL beside the retained M1 snapshot. Inherits five checkout regressions. */
class PaymentM6PreservedIT extends CheckoutM5PreservedIT {
    private final VnpayProtocol fixtureProtocol=new VnpayProtocol("TEST0001","synthetic-not-merchant-secret");
    private Map<String,String> fields(String id,String amount){
        var f=new TreeMap<String,String>();f.put("vnp_TmnCode","TEST0001");f.put("vnp_Amount",new BigDecimal(amount).multiply(BigDecimal.valueOf(100)).toPlainString());f.put("vnp_TxnRef",id.replace("-",""));f.put("vnp_ResponseCode","00");f.put("vnp_TransactionStatus","00");f.put("vnp_TransactionNo","123456789");f.put("vnp_OrderInfo","M6 synthetic callback fixture");return f;
    }
    private String signed(Map<String,String> fields){
        var all=new TreeMap<>(fields);all.put("vnp_SecureHash",fixtureProtocol.signPay(fields));
        return all.entrySet().stream().map(e->java.net.URLEncoder.encode(e.getKey(),java.nio.charset.StandardCharsets.UTF_8)+"="+java.net.URLEncoder.encode(e.getValue(),java.nio.charset.StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
    }
    private void callback(String query,String code)throws Exception{
        @SuppressWarnings("unchecked") ObjectProvider<VnpayProtocol> provider=mock(ObjectProvider.class);when(provider.getIfAvailable()).thenReturn(fixtureProtocol);
        // Wire/engine check within this test's rollback TX, not ACK-after-commit or security proof.
        MockMvcBuilders.standaloneSetup(new PaymentCallbackController(provider,payments)).build().perform(get(URI.create("/payments/vnpay/ipn?"+query))).andExpect(status().isOk()).andExpect(jsonPath("$.RspCode").value(code));
    }
    @Test void fixtureSignedInvalidCallbacksCannotMutateOrderOrStock()throws Exception{
        add(member);var o=checkout.checkout(member,input(checkout.preview(member,1)));var before=jdbc.queryForList("SELECT * FROM inventory");var f=fields(o.order_id(),o.amount_vnd());String good=signed(f);
        callback(good.substring(0,good.length()-1)+(good.endsWith("0")?"1":"0"),"97");
        f.put("vnp_TmnCode","OTHER001");callback(signed(f),"97");f.put("vnp_TmnCode","TEST0001");f.put("vnp_Amount","1");callback(signed(f),"04");
        f=fields(UUID.randomUUID().toString(),o.amount_vnd());callback(signed(f),"01");callback(good+"&vnp_Amount=1","99");callback(good+"&unexpected=value","99");
        assertThat(jdbc.queryForList("SELECT * FROM inventory")).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_events WHERE attempt_id=(SELECT id FROM payment_attempts WHERE order_id=(SELECT id FROM orders WHERE public_id=?))",Long.class,o.order_id())).isZero();
    }
    @Test void fixtureRepeatedIpnAndFailureAfterSuccessNeverConsumeTwice()throws Exception{
        add(member);var o=checkout.checkout(member,input(checkout.preview(member,1)));var f=fields(o.order_id(),o.amount_vnd());String good=signed(f);callback(good,"00");var stock=jdbc.queryForList("SELECT * FROM inventory");callback(good,"02");f.put("vnp_ResponseCode","24");f.put("vnp_TransactionStatus","02");callback(signed(f),"02");
        assertThat(jdbc.queryForList("SELECT * FROM inventory")).isEqualTo(stock);assertThat(checkout.view(member,o.order_id()).payment_state()).isEqualTo("SUCCEEDED");
    }
    private PaymentQueryJobs jobs(long seconds){
        Clock atTime=Clock.fixed(at.plusSeconds(seconds),ZoneOffset.UTC);
        return new PaymentQueryJobs(jdbc,atTime,new PaymentTransitions(jdbc,atTime));
    }
    private VnpayProtocol.Notification paid(String id,String amount){
        return new VnpayProtocol.Notification(id.replace("-",""),new BigDecimal(amount).multiply(BigDecimal.valueOf(100)).toPlainString(),"00","00","123456789",at);
    }
    @Test void selectedClaimPreservesDueRevisionAndOtherJobs(){
        add(member);var order=checkout.checkout(member,input(checkout.preview(member,1)));
        var before=jdbc.queryForList("SELECT * FROM payment_query_jobs");
        assertThat(jobs(299).claimSelected(order.order_id(),0)).isEmpty();
        assertThat(jobs(300).claimSelected(order.order_id(),1)).isEmpty();
        assertThat(jdbc.queryForList("SELECT * FROM payment_query_jobs")).isEqualTo(before);
        var claim=jobs(300).claimSelected(order.order_id(),0).orElseThrow();
        assertThat(jobs(300).claimSelected(order.order_id(),0)).isEmpty();
        assertThat(claim.request().reference()).isEqualTo(order.order_id().replace("-",""));
        assertThat(claim.revision()).isEqualTo(1);
        assertThat(jobs(300).finish(claim,null,"VNPAY_QUERY_TIMEOUT")).isTrue();
        assertThat(jdbc.queryForObject("SELECT attempts FROM payment_query_jobs WHERE id=?",Long.class,claim.job())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state FROM payment_attempts WHERE id=?",String.class,claim.attempt())).isEqualTo("PENDING");
    }
    @Test void selectedPaidVerificationUsesSharedEngineWithoutSecondConsume(){
        add(member);var order=checkout.checkout(member,input(checkout.preview(member,1)));
        var notification=paid(order.order_id(),order.amount_vnd());
        assertThat(payments.applyVerified(notification,PaymentTransitions.Source.IPN)).isEqualTo(PaymentTransitions.Ack.APPLIED);
        var stock=jdbc.queryForList("SELECT * FROM inventory");
        var claim=jobs(300).claimSelected(order.order_id(),0).orElseThrow();
        assertThat(jobs(300).finish(claim,new VnpayQueryResponseParser.Result("00",notification),null)).isTrue();
        assertThat(jdbc.queryForList("SELECT * FROM inventory")).isEqualTo(stock);
        assertThat(jdbc.queryForObject("SELECT kind FROM payment_events WHERE attempt_id=? AND kind LIKE 'QUERY_%'",String.class,claim.attempt())).isEqualTo("QUERY_AFTER_SUCCESS");
        assertThat(jobs(300).finish(claim,new VnpayQueryResponseParser.Result("00",notification),null)).isFalse();
        assertThat(jobs(301).claimSelected(order.order_id(),1)).isEmpty();
    }
    @Test void leaseTakeoverFencesOldResponse(){
        add(member);var order=checkout.checkout(member,input(checkout.preview(member,1)));
        var old=jobs(300).claimSelected(order.order_id(),0).orElseThrow();
        assertThat(jobs(389).claimSelected(order.order_id(),1)).isEmpty();
        var next=jobs(390).claimSelected(order.order_id(),1).orElseThrow();
        var response=new VnpayQueryResponseParser.Result("00",paid(order.order_id(),order.amount_vnd()));
        assertThat(jobs(390).finish(old,response,null)).isFalse();
        assertThat(jobs(390).finish(next,response,null)).isTrue();
        assertThat(reserved()).isZero();
    }
    @Test void selectedQueryCannotRenewOriginalWallBudget(){
        add(member);var order=checkout.checkout(member,input(checkout.preview(member,1)));
        var deadline=jdbc.queryForObject("SELECT deadline FROM payment_query_jobs WHERE attempt_id=(SELECT id FROM payment_attempts WHERE order_id=(SELECT id FROM orders WHERE public_id=?))",(r,n)->r.getObject(1,LocalDateTime.class),order.order_id());
        assertThat(jobs(86400).claimSelected(order.order_id(),0)).isEmpty();
        LocalDateTime after=jdbc.queryForObject("SELECT deadline FROM payment_query_jobs WHERE attempt_id=(SELECT id FROM payment_attempts WHERE order_id=(SELECT id FROM orders WHERE public_id=?))",(r,n)->r.getObject(1,LocalDateTime.class),order.order_id());
        assertThat(after).isEqualTo(deadline);
        assertThat(checkout.view(member,order.order_id()).payment_state()).isEqualTo("EXPIRED");
        assertThat(reserved()).isZero();
    }
    @Test void lateSuccessInsufficientIsPaidExceptionAndNoPartialConsume(){
        add(member);var order=checkout.checkout(member,input(checkout.preview(member,1)));
        payments.cancel(member.id(),order.order_id());
        jdbc.update("UPDATE inventory SET on_hand=0 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",product);
        var before=jdbc.queryForList("SELECT * FROM inventory");
        assertThat(payments.applyVerified(paid(order.order_id(),order.amount_vnd()),PaymentTransitions.Source.IPN)).isEqualTo(PaymentTransitions.Ack.APPLIED);
        assertThat(payments.readAndExpire(member.id(),order.order_id()).fulfillmentState()).isEqualTo("PAYMENT_EXCEPTION");
        assertThat(jdbc.queryForList("SELECT * FROM inventory")).isEqualTo(before);
        assertThat(payments.cancel(member.id(),order.order_id()).accepted()).isFalse();
    }
}
