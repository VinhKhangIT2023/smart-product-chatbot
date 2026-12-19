package thesis.webplatform;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.cart.*;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.checkout.*;
import thesis.webplatform.order.*;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@TestPropertySource(properties={"thesis.payment.enabled=true","thesis.payment.tmn-code=TEST0001","thesis.payment.hash-secret=synthetic-not-merchant-secret","thesis.payment.public-base-url=https://synthetic.ngrok-free.app"})
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class OrderIT extends CheckoutFixture {
    @Autowired OrderService orders;
    @Autowired PaymentTransitions payments;
    @Autowired CatalogReadService catalog;
    @Autowired MockMvc mvc;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    private CheckoutService.OrderView held(){add(owner,product,2);return checkout.checkout(owner,input(quote(owner)));}
    private VnpayProtocol.Notification paid(CheckoutService.OrderView order){return new VnpayProtocol.Notification(order.order_id().replace("-",""),new BigDecimal(order.amount_vnd()).multiply(new BigDecimal("100")).toPlainString(),"00","00","123456789",null);}
    private String key(){return UUID.randomUUID().toString();}
    private long quantity(){return number("SELECT COALESCE(SUM(quantity),0) FROM cart_items");}
    @Test void ownListDetailSnapshotAndNoAdminBlanketAccess()throws Exception {
        var order=held();jdbc.update("UPDATE generation_products SET effective_price_vnd=26000 WHERE generation_id=?",generation);
        var detail=orders.detail(owner,order.order_id());assertThat(detail.amount_vnd()).isEqualTo("50000");assertThat(detail.items().get(0).unit_price_vnd()).isEqualTo("25000");assertThat(detail.recipient_name()).isEqualTo("Synthetic recipient");assertThat(detail.toString()).doesNotContain(detail.recipient_name(),detail.recipient_phone(),detail.recipient_address());
        assertThat(orders.list(owner,0,20).total()).isEqualTo("1");assertThat(orders.list(other,0,20).items()).isEmpty();assertThat(orders.list(owner,1,1).items()).isEmpty();
        error("ORDER_NOT_FOUND",()->orders.detail(other,order.order_id()));error("ORDER_NOT_FOUND",()->orders.detail(admin,order.order_id()));
        mvc.perform(get("/api/orders/"+order.order_id()).with(user(owner))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.data.order.items[0].unit_price_vnd").value("25000")).andExpect(jsonPath("$.data.payment_url").value(org.hamcrest.Matchers.startsWith("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html?")));
        mvc.perform(get("/api/orders/"+order.order_id()).with(user(admin))).andExpect(status().isNotFound());
    }
    @Test void everyVisiblePendingOrderExpiresWithoutSchedulerOrFakePaid() {
        var one=held();var two=held();var deadline=Instant.parse(two.expires_at());
        var manual=new OrderService(jdbc,new PaymentTransitions(jdbc,Clock.fixed(deadline,ZoneOffset.UTC)),json,transactions);
        var page=manual.list(owner,0,20);assertThat(page.items()).hasSize(2).allMatch(o->o.payment_state().equals("EXPIRED"));assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM payment_events WHERE verified=TRUE")).isZero();
        manual.list(owner,0,20);assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(2);
    }
    @Test void cancelOnceNoAutoRestoreAndPaidCannotBeCancelled()throws Exception {
        var order=held();mvc.perform(post("/api/orders/"+order.order_id()+"/cancel").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content("{}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.payment_state").value("CANCELLED"));assertThat(orders.cancel(owner,order.order_id()).accepted()).isFalse();assertThat(reserved()).isZero();assertThat(quantity()).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);
        mvc.perform(post("/api/orders/"+order.order_id()+"/cancel").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content("{}")).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("ORDER_NOT_PENDING"));
        var another=held();payments.applyVerified(paid(another),PaymentTransitions.Source.IPN);assertThat(orders.cancel(owner,another.order_id()).accepted()).isFalse();assertThat(orders.detail(owner,another.order_id()).payment_state()).isEqualTo("SUCCEEDED");assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);
    }
    @Test void cancelAtExactDeadlineCommitsExpiryEvenThoughRejected() {
        var order=held();var clock=Clock.fixed(Instant.parse(order.expires_at()),ZoneOffset.UTC);
        var manual=new OrderService(jdbc,new PaymentTransitions(jdbc,clock),json,transactions);
        var outcome=manual.cancel(owner,order.order_id());assertThat(outcome.accepted()).isFalse();assertThat(outcome.order().paymentState()).isEqualTo("EXPIRED");assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM payment_events WHERE kind='LOCAL_EXPIRY'")).isEqualTo(1);
    }
    @Test void reAddCombinesOnceAtCurrentPriceWithoutHoldOrOrder()throws Exception {
        var order=held();orders.cancel(owner,order.order_id());add(owner,product,1);jdbc.update("UPDATE generation_products SET effective_price_vnd=26000 WHERE generation_id=?",generation);
        var key=key();var first=carts.reAdd(owner,order.order_id(),key);assertThat(first.accepted()).isTrue();assertThat(quantity()).isEqualTo(3);assertThat(first.cart().items().get(0).card().effective_price_vnd()).isEqualTo("26000");assertThat(first.cart().total_vnd()).isEqualTo("78000");assertThat(first.cart().ready()).isTrue();
        long version=number("SELECT version FROM carts WHERE account_id=?",owner.id());var again=carts.reAdd(owner,order.order_id(),key);assertThat(again.receipt()).isEqualTo(first.receipt());assertThat(quantity()).isEqualTo(3);assertThat(number("SELECT version FROM carts WHERE account_id=?",owner.id())).isEqualTo(version);assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='ORDER_READD'")).isEqualTo(1);
        mvc.perform(post("/api/orders/"+order.order_id()+"/re-add-to-cart").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content("{\"operation_key\":\""+key+"\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.cart.total_vnd").value("78000"));assertThat(quantity()).isEqualTo(3);
    }
    @Test void retryReceiptBeforeChangedOrderAndCatalogDoesNotAddAgain() {
        var order=held();orders.cancel(owner,order.order_id());var key=key();assertThat(carts.reAdd(owner,order.order_id(),key).accepted()).isTrue();payments.applyVerified(paid(order),PaymentTransitions.Source.IPN);jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        assertThat(carts.reAdd(owner,order.order_id(),key).accepted()).isTrue();assertThat(quantity()).isEqualTo(2);assertThat(carts.reAdd(owner,order.order_id(),key()).code()).isEqualTo("ORDER_READD_NOT_ALLOWED");assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='LATE_CONSUME'")).isEqualTo(1);
    }
    @Test void reAddKeepsDisabledAndInsufficientLinesAndExplainsIssues() {
        var order=held();orders.cancel(owner,order.order_id());jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);jdbc.update("UPDATE inventory SET on_hand=1 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",product);
        var result=carts.reAdd(owner,order.order_id(),key());assertThat(result.accepted()).isTrue();assertThat(quantity()).isEqualTo(2);assertThat(result.cart().ready()).isFalse();assertThat(result.cart().items().get(0).issue()).isNotBlank();assertThat(result.cart().total_vnd()).isNull();assertThat(reserved()).isZero();
    }
    @Test void reAddOverflowIsAllOrNoneAndExactDeadlineStillReleases() {
        add(owner,product,2);add(owner,second,1);var order=checkout.checkout(owner,input(quote(owner)));var clock=Clock.fixed(Instant.parse(order.expires_at()),ZoneOffset.UTC);
        long cart=number("SELECT id FROM carts WHERE account_id=?",owner.id());jdbc.update("INSERT INTO cart_items(cart_id,product_id,quantity) VALUES(?,(SELECT id FROM products WHERE product_id=?),?)",cart,second,Long.MAX_VALUE);
        long version=number("SELECT version FROM carts WHERE id=?",cart);var manual=new CartService(jdbc,catalog,json,clock);
        var outcome=new TransactionTemplate(transactions).execute(s->manual.reAdd(owner,order.order_id(),key()));assertThat(outcome.accepted()).isFalse();assertThat(outcome.code()).isEqualTo("QUANTITY_OVERFLOW");assertThat(number("SELECT COUNT(*) FROM cart_items")).isEqualTo(1);assertThat(number("SELECT version FROM carts WHERE id=?",cart)).isEqualTo(version);assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='ORDER_READD'")).isZero();assertThat(reserved()).isZero();assertThat(orders.detail(owner,order.order_id()).payment_state()).isEqualTo("EXPIRED");
    }
    @Test void reAddWrongOwnerConflictAndUnsettledDoNotMutate() {
        var pending=held();assertThat(carts.reAdd(owner,pending.order_id(),key()).code()).isEqualTo("ORDER_READD_NOT_ALLOWED");error("ORDER_NOT_FOUND",()->carts.reAdd(other,pending.order_id(),key()));error("ORDER_NOT_FOUND",()->carts.reAdd(admin,pending.order_id(),key()));assertThat(reserved()).isEqualTo(2);
        orders.cancel(owner,pending.order_id());var key=key();carts.reAdd(owner,pending.order_id(),key);var another=checkout.checkout(owner,input(quote(owner)));orders.cancel(owner,another.order_id());assertThat(carts.reAdd(owner,another.order_id(),key).code()).isEqualTo("OPERATION_KEY_CONFLICT");assertThat(quantity()).isZero();assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='ORDER_READD'")).isEqualTo(1);
    }
    @Test void reAddAndReceiptRollbackTogether() {
        var order=held();orders.cancel(owner,order.order_id());long version=number("SELECT version FROM carts WHERE account_id=?",owner.id());var key=key();
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(s->{carts.reAdd(owner,order.order_id(),key);throw new IllegalStateException("Synthetic post-readd failure");})).isInstanceOf(IllegalStateException.class);assertThat(quantity()).isZero();assertThat(number("SELECT version FROM carts WHERE account_id=?",owner.id())).isEqualTo(version);assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='ORDER_READD'")).isZero();assertThat(carts.reAdd(owner,order.order_id(),key).accepted()).isTrue();assertThat(quantity()).isEqualTo(2);
    }
    @Test void simultaneousReAddSameKeyOnlyOneSum()throws Exception {
        var order=held();orders.cancel(owner,order.order_id());var key=key();var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var a=pool.submit(()->{start.await();return carts.reAdd(owner,order.order_id(),key);});var b=pool.submit(()->{start.await();return carts.reAdd(owner,order.order_id(),key);});start.countDown();assertThat(a.get(15,TimeUnit.SECONDS).accepted()).isTrue();assertThat(b.get(15,TimeUnit.SECONDS).accepted()).isTrue();assertThat(quantity()).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='ORDER_READD'")).isEqualTo(1);assertThat(reserved()).isZero();}finally{pool.shutdownNow();}
    }
    @Test void cancelCanRacePaidButNeverReleaseConsumed()throws Exception {
        var order=held();var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var a=pool.submit(()->{start.await();return orders.cancel(owner,order.order_id());});var b=pool.submit(()->{start.await();return payments.applyVerified(paid(order),PaymentTransitions.Source.IPN);});start.countDown();a.get(15,TimeUnit.SECONDS);b.get(15,TimeUnit.SECONDS);assertThat(orders.detail(owner,order.order_id()).payment_state()).isEqualTo("SUCCEEDED");assertThat(reserved()).isZero();assertThat(number("SELECT SUM(on_hand) FROM inventory")).isEqualTo(18);assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind IN ('CONSUME','LATE_CONSUME')")).isEqualTo(1);}finally{pool.shutdownNow();}
    }
    @Test void adminExceptionListIsNarrowAndOwnerWarningHasNoReadd()throws Exception {
        var order=held();orders.cancel(owner,order.order_id());jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);payments.applyVerified(paid(order),PaymentTransitions.Source.IPN);
        assertThat(orders.detail(owner,order.order_id()).fulfillment_state()).isEqualTo("PAYMENT_EXCEPTION");assertThat(carts.reAdd(owner,order.order_id(),key()).code()).isEqualTo("ORDER_READD_NOT_ALLOWED");error("ACCESS_DENIED",()->orders.exceptions(owner,0,20));
        var response=mvc.perform(get("/api/admin/payment-exceptions").with(user(admin))).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].order_id").value(order.order_id())).andReturn().getResponse().getContentAsString();assertThat(response).doesNotContain("recipient","email","Synthetic demo address","0900000000","account_id");assertThat(orders.exceptions(admin,0,20).total()).isEqualTo("1");mvc.perform(get("/api/orders/"+order.order_id()).with(user(admin))).andExpect(status().isNotFound());
    }
    @Test void strictHttpSchemaCsrfAndCurrentAccountGuard()throws Exception {
        var order=held();mvc.perform(get("/api/orders")).andExpect(status().isUnauthorized());mvc.perform(get("/api/admin/payment-exceptions").with(user(owner))).andExpect(status().isForbidden());
        for(String query:List.of("?account_id=1","?page=1&page=2","?size=101","?page=-1","?size=0"))mvc.perform(get("/api/orders"+query).with(user(owner))).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/orders/"+order.order_id()+"/cancel").with(user(owner)).contentType("application/json").content("{}")).andExpect(status().isForbidden());
        for(String body:List.of("{\"paid\":true}","{}{}","{\"operation_key\":\"invalid\"}","{\"operation_key\":\""+key()+"\",\"account_id\":1}"))mvc.perform(post("/api/orders/"+order.order_id()+"/re-add-to-cart").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/orders/"+order.order_id()+"/cancel").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content("{\"payment_state\":\"PENDING\"}")).andExpect(status().isUnprocessableEntity());
        jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",owner.id());error("SESSION_EXPIRED",()->orders.detail(owner,order.order_id()));assertThat(reserved()).isEqualTo(2);
    }
    @Test void renderedPrivatePagesEscapeIdsAndKeepCsrf()throws Exception {
        var order=held();mvc.perform(get("/account/orders").with(user(owner))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        var html=mvc.perform(get("/account/orders/"+order.order_id()).with(user(owner))).andExpect(status().isOk()).andExpect(header().string("Referrer-Policy","no-referrer")).andReturn().getResponse().getContentAsString();assertThat(html).contains("name=\"orders-csrf\"","data-order-id=\""+order.order_id()+"\"").doesNotContain("th:content=","Synthetic recipient");mvc.perform(get("/account/orders/"+order.order_id()).with(user(other))).andExpect(status().isNotFound());
        mvc.perform(get("/admin/payment-exceptions").with(user(admin))).andExpect(status().isOk());mvc.perform(get("/admin/payment-exceptions").with(user(owner))).andExpect(status().isForbidden());
    }
    @Test void actualJarRestartsKeepSnapshotAndReaddReceiptWithoutAnotherSum()throws Exception {
        String password="Synthetic-order-password-8";jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",passwords.encode(password),owner.id());
        add(owner,product,2);var input=input(quote(owner));var order=checkout.checkout(owner,input);orders.cancel(owner,order.order_id());var expected=new CheckoutService.OrderView(order.order_id(),order.amount_vnd(),order.expires_at(),"CANCELLED","NOT_STARTED");var key=key();
        var rounds=List.of(CheckoutProcessProbe.run(json,owner.getUsername(),password,input,expected,1,key),CheckoutProcessProbe.run(json,owner.getUsername(),password,input,expected,2,key));
        assertThat(rounds.get(0).get("readd_receipt_cart_version")).isEqualTo(rounds.get(1).get("readd_receipt_cart_version"));assertThat(quantity()).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='ORDER_READD'")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(reserved()).isZero();
        var jar=java.nio.file.Path.of("target/web-platform-0.0.1-SNAPSHOT.jar");var hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(jar)));
        var proof=Map.of("time_utc",Instant.now().toString(),"jar_sha256",hash,"layer","REAL packaged HTTP/MySQL test; synthetic order and same readd key across two processes; no provider","rounds",rounds,"one_readd_receipt",true,"same_cart_version",true,"one_order_no_hold",true,"result","PASS");
        java.nio.file.Files.writeString(java.nio.file.Path.of("docs/verification/evidence/2026-10-09-W17/process-readd-"+UUID.randomUUID()+".json"),json.writeValueAsString(proof),java.nio.file.StandardOpenOption.CREATE_NEW);
    }
}

