package thesis.webplatform;

import java.math.BigDecimal;
import java.net.URI;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import thesis.webplatform.account.AccountNavigation;
import thesis.webplatform.checkout.*;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@TestPropertySource(properties={"thesis.payment.enabled=true","thesis.payment.tmn-code=TEST0001","thesis.payment.hash-secret=synthetic-not-merchant-secret","thesis.payment.public-base-url=https://synthetic.ngrok-free.app"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class PaymentCallbackIT extends CheckoutFixture {
    @Autowired MockMvc mvc;
    @Autowired VnpayProtocol protocol;
    @Autowired CheckoutPaymentGateway gateway;
    @Autowired PaymentTransitions engine;
    @Autowired PasswordEncoder passwords;
    private CheckoutService.OrderView held(){add(owner,product,2);return checkout.checkout(owner,input(quote(owner)));}
    private Map<String,String> fields(CheckoutService.OrderView o){var values=new TreeMap<String,String>();values.put("vnp_TmnCode","TEST0001");values.put("vnp_Amount",new BigDecimal(o.amount_vnd()).multiply(new BigDecimal("100")).toPlainString());values.put("vnp_TxnRef",o.order_id().replace("-",""));values.put("vnp_ResponseCode","00");values.put("vnp_TransactionStatus","00");values.put("vnp_TransactionNo","123456789");values.put("vnp_OrderInfo","Synthetic order");return values;}
    private String query(Map<String,String> fields){var all=new TreeMap<>(fields);all.put("vnp_SecureHash",protocol.signPay(fields));return all.entrySet().stream().map(e->java.net.URLEncoder.encode(e.getKey(),java.nio.charset.StandardCharsets.UTF_8)+"="+java.net.URLEncoder.encode(e.getValue(),java.nio.charset.StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));}
    private void ack(String query,String code)throws Exception{mvc.perform(get(URI.create("/payments/vnpay/ipn?"+query))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.RspCode").value(code)).andExpect(jsonPath("$.request_id").doesNotExist());}
    @Test void publicSignedIpnCommitsSuccessThenDuplicateAckWithoutSessionOrCsrf()throws Exception{
        var o=held();String query=query(fields(o));ack(query,"00");assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("SUCCEEDED");assertThat(reserved()).isZero();assertThat(number("SELECT SUM(on_hand) FROM inventory")).isEqualTo(18);ack(query,"02");assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='CONSUME'")).isEqualTo(1);
    }
    @Test void badSignatureTerminalAmountAndMissingReferenceCannotWrite()throws Exception{
        var o=held();var fields=fields(o);String raw=query(fields);ack(raw.substring(0,raw.length()-1)+(raw.endsWith("0")?"1":"0"),"97");
        fields.put("vnp_TmnCode","OTHER001");ack(query(fields),"97");fields.put("vnp_TmnCode","TEST0001");fields.put("vnp_Amount","1");ack(query(fields),"04");fields.put("vnp_Amount","5000000");fields.put("vnp_TxnRef",UUID.randomUUID().toString().replace("-",""));ack(query(fields),"01");
        ack(raw+"&vnp_Amount=5000000","99");assertThat(reserved()).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
    }
    @Test void databaseFailureAck99RollsBackClaimAndStockThenProviderRetryWorks()throws Exception{
        var o=held();String query=query(fields(o));jdbc.update("UPDATE inventory SET reserved=1 WHERE product_id=?",productIds.get(0));ack(query,"99");assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("PENDING");assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='CONSUME'")).isZero();
        jdbc.update("UPDATE inventory SET reserved=2 WHERE product_id=?",productIds.get(0));ack(query,"00");assertThat(reserved()).isZero();
    }
    @Test void returnNeverReflectsQueryConfirmsPaidOrGrantsPrivateAccess()throws Exception{
        var o=held();mvc.perform(get(URI.create("/payments/vnpay/return?"+query(fields(o))+"&secret=%3Cscript%3E"))).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("chưa xác nhận thanh toán"))).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("<script>"))));
        assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("PENDING");assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
        mvc.perform(post("/payments/vnpay/ipn")).andExpect(status().isForbidden());mvc.perform(get("/admin/users")).andExpect(status().isUnauthorized());
        mvc.perform(get(URI.create("/payments/vnpay/ipn?"+query(fields(o)))).content("unexpected body")).andExpect(jsonPath("$.RspCode").value("99"));assertThat(reserved()).isEqualTo(2);
    }
    @Test void gatewayReloadsPendingSnapshotAndNeverReturnsUrlForEndedAttempt(){
        var o=held();String url=gateway.paymentUrl(o,"127.0.0.1");assertThat(url).startsWith(VnpayPayRequest.PAY_URL+"?").contains("vnp_Amount=5000000","vnp_TxnRef="+o.order_id().replace("-",""));
        engine.cancel(owner.id(),o.order_id());assertThat(gateway.paymentUrl(o,"127.0.0.1")).isNull();assertThat(reserved()).isZero();
    }
    @Test void verifiedReturnOpensExactOrderBeforeAndAfterIpnToOwnerOnly()throws Exception{
        var order=held();
        var returnQuery=query(fields(order));
        var page="/account/orders/"+order.order_id()+"/payment-result";
        var statusUrl="/api/orders/"+order.order_id()+"/payment-result";
        var session=new MockHttpSession();
        mvc.perform(get(URI.create("/payments/vnpay/return?"+returnQuery)).session(session))
            .andExpect(status().isSeeOther()).andExpect(redirectedUrl(page))
            .andExpect(header().string("Referrer-Policy","no-referrer"));
        assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
        assertThat(reserved()).isEqualTo(2);
        var unauthenticated=mvc.perform(get(page).session(session)).andExpect(status().isFound())
            .andExpect(redirectedUrl("/auth/login")).andReturn();
        assertThat(AccountNavigation.target(unauthenticated.getRequest())).isEqualTo(page);
        String password="Synthetic-vnpay-result-8";
        jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",passwords.encode(password),owner.id());
        mvc.perform(post("/auth/login").session(session).with(csrf()).param("email",owner.getUsername()).param("password",password))
            .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl(page));
        var visible=mvc.perform(get(page).session(session)).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse().getContentAsString();
        assertThat(visible).contains("data-state=\"WAITING\"","50.000 ₫","Đang xác nhận thanh toán")
            .doesNotContain("Synthetic recipient", "vnp_SecureHash", "Tiếp tục thanh toán");
        mvc.perform(get(statusUrl).with(user(other))).andExpect(status().isNotFound());
        mvc.perform(get(statusUrl).with(user(admin))).andExpect(status().isNotFound());
        mvc.perform(get(statusUrl).with(user(owner))).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("WAITING"));
        ack(returnQuery,"00");
        mvc.perform(get(statusUrl).with(user(owner))).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.state").value("SUCCEEDED")).andExpect(jsonPath("$.data.recipient_name").doesNotExist());
        mvc.perform(get(URI.create("/payments/vnpay/return?"+returnQuery))).andExpect(redirectedUrl(page));
        assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='CONSUME'")).isEqualTo(1);
    }
    @Test void resultDistinguishesReleaseFailureAndLateSuccessException()throws Exception{
        var order=held();
        var page="/api/orders/"+order.order_id()+"/payment-result";
        var signed=fields(order);
        signed.put("vnp_Amount","1");
        mvc.perform(get(URI.create("/payments/vnpay/return?"+query(signed)))).andExpect(status().isOk())
            .andExpect(header().doesNotExist("Location"));
        engine.cancel(owner.id(),order.order_id());
        mvc.perform(get(page).with(user(owner))).andExpect(jsonPath("$.data.state").value("WAITING"));
        jdbc.update("UPDATE inventory SET on_hand=0 WHERE product_id=?",productIds.get(0));
        ack(query(fields(order)),"00");
        mvc.perform(get(page).with(user(owner))).andExpect(jsonPath("$.data.state").value("EXCEPTION"));
        jdbc.update("UPDATE inventory SET on_hand=10 WHERE product_id=?",productIds.get(0));
        var failed=held();var failure=fields(failed);failure.put("vnp_ResponseCode","24");failure.put("vnp_TransactionStatus","02");
        mvc.perform(get(URI.create("/payments/vnpay/return?"+query(failure))))
            .andExpect(redirectedUrl("/account/orders/"+failed.order_id()+"/payment-result"));
        ack(query(failure),"00");
        mvc.perform(get("/api/orders/"+failed.order_id()+"/payment-result").with(user(owner)))
            .andExpect(jsonPath("$.data.state").value("FAILED"));
    }
    @Test void configuredHttpCheckoutCreatesOneHoldAndReplaysSameUrlAfterCommit()throws Exception{
        add(owner,product,2);var request=input(quote(owner));String body=json.writeValueAsString(Map.of("checkout_key",request.checkoutKey(),"cart_version",request.cartVersion(),"quote_id",request.quoteId(),"recipient_name",request.recipientName(),"recipient_phone",request.recipientPhone(),"recipient_address",request.recipientAddress()));
        mvc.perform(post("/api/checkouts").with(user(owner)).contentType("application/json").content(body)).andExpect(status().isForbidden());
        String first=mvc.perform(post("/api/checkouts").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.data.payment_state").value("PENDING")).andExpect(jsonPath("$.data.payment_url").value(org.hamcrest.Matchers.startsWith(VnpayPayRequest.PAY_URL))).andReturn().getResponse().getContentAsString();
        String again=mvc.perform(post("/api/checkouts").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(first).get("data")).isEqualTo(json.readTree(again).get("data"));assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(reserved()).isEqualTo(2);
    }
}
