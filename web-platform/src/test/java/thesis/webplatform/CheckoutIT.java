package thesis.webplatform;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import thesis.webplatform.checkout.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Synthetic committed fixtures, guarded test schema. No real catalog/provider/recipient. */
@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class CheckoutIT extends CheckoutFixture {
    @Autowired MockMvc mvc;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;

    @Test void previewDoesNotHoldAndCheckoutIsOneSnapshotAtomicCommit(){
        add(owner,product,2);add(owner,second,3);var q=quote(owner);assertThat(q.total_vnd()).isEqualTo("125000");assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM orders")).isZero();
        var order=checkout.checkout(owner,input(q));assertThat(order.amount_vnd()).isEqualTo("125000");assertThat(order.payment_state()).isEqualTo("PENDING");assertThat(reserved()).isEqualTo(5);assertThat(number("SELECT SUM(on_hand) FROM inventory")).isEqualTo(20);
        assertThat(carts.view(new CartOwner(owner,null)).items()).isEmpty();assertThat(number("SELECT COUNT(*) FROM order_items")).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='HOLD'")).isEqualTo(2);
        assertThat(number("SELECT TIMESTAMPDIFF(SECOND,created_at,expires_at) FROM orders")).isEqualTo(900);assertThat(number("SELECT COUNT(*) FROM payment_attempts WHERE LENGTH(txn_ref)=32 AND provider='VNPAY_SANDBOX'")).isEqualTo(1);
    }
    @Test void replayBeforeRemovedCartAndUnavailableCatalogButConflictNeverCreates(){
        add(owner,product,2);var request=input(quote(owner));var first=checkout.checkout(owner,request);jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        assertThat(checkout.checkout(owner,request)).isEqualTo(first);assertThat(checkout.replay(owner,request)).contains(first);
        error("CHECKOUT_CONFLICT",()->checkout.checkout(owner,new CheckoutInput(request.checkoutKey(),request.cartVersion(),request.quoteId(),"Other synthetic name",request.recipientPhone(),request.recipientAddress())));
        assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(reserved()).isEqualTo(2);
    }
    @Test void foreignQuoteAndOrderArePrivateIncludingAdminAndRevokedOwner(){
        add(owner,product,1);var q=quote(owner);add(other,product,1);add(admin,product,1);
        error("QUOTE_NOT_FOUND",()->checkout.checkout(other,input(q)));error("QUOTE_NOT_FOUND",()->checkout.checkout(admin,input(q)));
        var request=input(q);var order=checkout.checkout(owner,request);error("ORDER_NOT_FOUND",()->checkout.view(admin,order.order_id()));error("ORDER_NOT_FOUND",()->checkout.view(other,order.order_id()));
        jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",owner.id());error("SESSION_EXPIRED",()->checkout.checkout(owner,request));assertThat(reserved()).isEqualTo(1);
    }
    @Test void staleCartQuoteGenerationOrPricesRequireFreshConfirmation(){
        add(owner,product,1);var stale=input(quote(owner));add(owner,second,1);error("CART_CHANGED",()->checkout.checkout(owner,stale));
        var changed=input(quote(owner));jdbc.update("UPDATE generation_products SET effective_price_vnd=26000 WHERE generation_id=? AND product_id=?",generation,productIds.get(0));error("PRICE_CHANGED",()->checkout.checkout(owner,changed));
        assertThat(number("SELECT COUNT(*) FROM orders")).isZero();assertThat(reserved()).isZero();assertThat(carts.view(new CartOwner(owner,null)).items()).hasSize(2);
    }
    @Test void quoteConsumedWithNewKeyCannotCreateSecondOrder(){
        add(owner,product,1);var q=quote(owner);checkout.checkout(owner,input(q));add(owner,product,1);
        var currentVersion=Long.parseLong(carts.view(new CartOwner(owner,null)).cart_version());
        error("QUOTE_CONSUMED",()->checkout.checkout(owner,new CheckoutInput(UUID.randomUUID().toString(),currentVersion,q.quote_id(),"Synthetic recipient","0900000000","Synthetic address")));
        assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(reserved()).isEqualTo(1);
    }
    @Test void disablingOrStockShortageRejectsWholeCartBeforeAnyHold(){
        add(owner,product,1);add(owner,second,2);var q=quote(owner);jdbc.update("UPDATE inventory SET on_hand=1 WHERE product_id=?",productIds.get(1));error("STOCK_SHORTAGE",()->checkout.checkout(owner,input(q)));assertThat(reserved()).isZero();
        jdbc.update("UPDATE inventory SET on_hand=10 WHERE product_id=?",productIds.get(1));jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",productIds.get(1));error("PRODUCT_UNAVAILABLE",()->checkout.checkout(owner,input(q)));
        assertThat(number("SELECT COUNT(*) FROM orders")).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements")).isZero();assertThat(carts.view(new CartOwner(owner,null)).items()).hasSize(2);
    }
    @Test void outerFailureAfterAllWritesRollsBackQuoteCartOrderReceiptsAndHolds(){
        add(owner,product,2);var q=quote(owner);var request=input(q);var tx=new TransactionTemplate(transactions);
        assertThatThrownBy(()->tx.execute(s->{checkout.checkout(owner,request);assertThat(reserved()).isEqualTo(2);throw new IllegalStateException("Synthetic downstream failure");})).isInstanceOf(IllegalStateException.class);
        assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM orders")).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements")).isZero();assertThat(number("SELECT COUNT(*) FROM client_operations WHERE kind='CHECKOUT'")).isZero();assertThat(number("SELECT COUNT(*) FROM checkout_quotes WHERE consumed_order_id IS NOT NULL")).isZero();assertThat(carts.view(new CartOwner(owner,null)).items().get(0).quantity()).isEqualTo("2");
    }
    @Test void twoOwnersCompeteForLastUnitOnlyOneAtomicOrder() throws Exception {
        jdbc.update("UPDATE inventory SET on_hand=1 WHERE product_id=?",productIds.get(0));add(owner,product,1);add(other,product,1);var a=input(quote(owner));var b=input(quote(other));var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var first=pool.submit(()->compete(start,owner,a));var second=pool.submit(()->compete(start,other,b));start.countDown();assertThat(List.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS))).containsExactlyInAnyOrder("PENDING","STOCK_SHORTAGE");assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(reserved()).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM cart_items")).isEqualTo(1);}finally{pool.shutdownNow();}
    }
    private String compete(CountDownLatch start,AccountPrincipal a,CheckoutInput in)throws Exception{start.await();try{return checkout.checkout(a,in).payment_state();}catch(CheckoutRequestException e){return e.code();}}
    @Test void concurrentSameKeyReplaysWinnerDespiteInitialReadSnapshot()throws Exception{
        add(owner,product,2);var request=input(quote(owner));var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var a=pool.submit(()->{start.await();return checkout.checkout(owner,request);});var b=pool.submit(()->{start.await();return checkout.checkout(owner,request);});start.countDown();assertThat(a.get(15,TimeUnit.SECONDS)).isEqualTo(b.get(15,TimeUnit.SECONDS));assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(reserved()).isEqualTo(2);}finally{pool.shutdownNow();}
    }
    @Test void deadlineReadAndReplayReleaseExactlyOnceEvenWithoutCleaner(){
        add(owner,product,2);var request=input(quote(owner));var first=checkout.checkout(owner,request);var deadline=Instant.parse(first.expires_at());var fixed=new CheckoutService(jdbc,json,Clock.fixed(deadline,ZoneOffset.UTC));var tx=new TransactionTemplate(transactions);
        assertThat(tx.execute(s->fixed.view(owner,first.order_id())).payment_state()).isEqualTo("EXPIRED");assertThat(tx.execute(s->fixed.checkout(owner,request)).payment_state()).isEqualTo("EXPIRED");assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM payment_events WHERE kind='LOCAL_EXPIRY' AND verified=FALSE")).isEqualTo(1);assertThat(carts.view(new CartOwner(owner,null)).items()).isEmpty();assertThat(number("SELECT SUM(on_hand) FROM inventory")).isEqualTo(20);
    }
    @Test void heldSnapshotSurvivesCatalogPriceAndDisableChanges(){
        add(owner,product,2);var request=input(quote(owner));var order=checkout.checkout(owner,request);jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",productIds.get(0));jdbc.update("UPDATE generation_products SET effective_price_vnd=99999 WHERE generation_id=?",generation);
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'SWITCHING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",UUID.randomUUID().toString(),generation);
        jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=(SELECT id FROM catalog_sync_jobs WHERE generation_id=?) WHERE id=1",generation);
        assertThat(checkout.view(owner,order.order_id()).amount_vnd()).isEqualTo("50000");assertThat(checkout.checkout(owner,request)).isEqualTo(order);assertThat(number("SELECT unit_price_vnd FROM order_items")).isEqualTo(25000);assertThat(reserved()).isEqualTo(2);
    }
    @Test void expiredMixedFxBlocksAllLinesButFixedQuoteHasNoArbitraryTtl(){
        add(owner,product,1);add(owner,second,1);String fx=UUID.randomUUID().toString();jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) VALUES(?,'W15_SYNTHETIC','USD','VND',25000,UTC_TIMESTAMP(6)-INTERVAL 73 HOUR,UTC_TIMESTAMP(6),?,'VALIDATED')",fx,"c".repeat(64));long id=number("SELECT id FROM fx_snapshots WHERE public_id=?",fx);fxIds.add(id);
        jdbc.update("UPDATE product_revisions SET pricing_mode='USD_DERIVED',fixed_price_vnd=NULL,source_price_usd=1 WHERE product_id=?",productIds.get(1));jdbc.update("UPDATE generation_products SET fx_snapshot_id=? WHERE generation_id=? AND product_id=?",id,generation,productIds.get(1));error("PRICE_UNAVAILABLE",()->quote(owner));assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM checkout_quotes")).isZero();
        carts.remove(new CartOwner(owner,null),second,2);assertThat(quote(owner).valid_until()).isNull();
    }
    @Test void wireLimitStopsQuoteBeforeStorageAndNoPartialHold(){
        add(owner,product,1);jdbc.update("UPDATE generation_products SET effective_price_vnd=10000000000 WHERE generation_id=?",generation);error("CHECKOUT_AMOUNT_OUT_OF_RANGE",()->quote(owner));assertThat(number("SELECT COUNT(*) FROM checkout_quotes")).isZero();assertThat(reserved()).isZero();
    }
    @Test void newCheckoutIsBlockedDuringSwitchingAndEmptyCartCannotQuote(){
        error("CART_EMPTY",()->checkout.preview(other,0));add(owner,product,1);var request=input(quote(owner));
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'SWITCHING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",UUID.randomUUID().toString(),generation);
        jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=(SELECT id FROM catalog_sync_jobs WHERE generation_id=?) WHERE id=1",generation);
        error("CATALOG_UNAVAILABLE",()->checkout.checkout(owner,request));assertThat(number("SELECT COUNT(*) FROM orders")).isZero();assertThat(reserved()).isZero();
    }
    @Test void productLocksHaveSameOrderEvenWhenCartsWereFilledInReverseOrder()throws Exception{
        add(owner,product,1);add(owner,second,1);add(other,second,1);add(other,product,1);var a=input(quote(owner));var b=input(quote(other));var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var first=pool.submit(()->compete(start,owner,a));var second=pool.submit(()->compete(start,other,b));start.countDown();assertThat(List.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS))).containsOnly("PENDING");assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(2);assertThat(reserved()).isEqualTo(4);}finally{pool.shutdownNow();}
    }
    @Test void usdQuoteLocksRoundedUnitAndExpiryAtSourcePlus72Hours(){
        add(owner,product,2);String fx=UUID.randomUUID().toString();var source=LocalDateTime.now(ZoneOffset.UTC).minusHours(1).withNano(0);
        jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) VALUES(?,'W15_SYNTHETIC','USD','VND',25000,?,UTC_TIMESTAMP(6),?,'VALIDATED')",fx,source,"c".repeat(64));long id=number("SELECT id FROM fx_snapshots WHERE public_id=?",fx);fxIds.add(id);
        jdbc.update("UPDATE product_revisions SET pricing_mode='USD_DERIVED',fixed_price_vnd=NULL,source_price_usd=1.00002 WHERE product_id=?",productIds.get(0));jdbc.update("UPDATE generation_products SET effective_price_vnd=25001,fx_snapshot_id=? WHERE generation_id=? AND product_id=?",id,generation,productIds.get(0));
        var q=quote(owner);assertThat(q.total_vnd()).isEqualTo("50002");assertThat(q.valid_until()).isEqualTo(source.plusHours(72).toInstant(ZoneOffset.UTC).toString());
        var fixed=new CheckoutService(jdbc,json,Clock.fixed(source.plusHours(72).plusNanos(1000).toInstant(ZoneOffset.UTC),ZoneOffset.UTC));var tx=new TransactionTemplate(transactions);error("PRICE_CHANGED",()->tx.execute(s->fixed.checkout(owner,input(q))));assertThat(reserved()).isZero();
        var order=checkout.checkout(owner,input(q));assertThat(order.amount_vnd()).isEqualTo("50002");assertThat(number("SELECT fx_snapshot_id FROM order_items")).isEqualTo(id);
    }
    @Test void httpStrictSchemaCsrfAndMissingProviderNeverCreatesHold()throws Exception{
        add(owner,product,1);var q=quote(owner);var input=input(q);String body=json.writeValueAsString(Map.of("checkout_key",input.checkoutKey(),"cart_version",input.cartVersion(),"quote_id",input.quoteId(),"recipient_name",input.recipientName(),"recipient_phone",input.recipientPhone(),"recipient_address",input.recipientAddress()));
        mvc.perform(get("/checkout")).andExpect(status().isUnauthorized());mvc.perform(get("/checkout").with(user(owner))).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Xác nhận đơn demo")));
        mvc.perform(post("/api/checkouts").with(user(owner)).contentType("application/json").content(body)).andExpect(status().isForbidden());
        mvc.perform(post("/api/checkouts").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("PAYMENT_NOT_CONFIGURED"));
        mvc.perform(post("/api/checkouts/preview").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content("{\"cart_version\":1,\"account_id\":1}")).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/checkouts/preview").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content("{\"cart_version\":1,\"cart_version\":1}")).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/checkouts/preview").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content(" ".repeat(4097))).andExpect(status().isPayloadTooLarge());
        mvc.perform(post("/api/checkouts?account_id=1").with(user(owner)).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/checkouts").with(user(owner)).with(csrf().asHeader()).contentType("text/plain").content(body)).andExpect(status().isUnsupportedMediaType());assertThat(number("SELECT COUNT(*) FROM orders")).isZero();assertThat(reserved()).isZero();
    }
    @Test void packagedRestartsReplayPendingThenExpiredSnapshotWithoutGateway()throws Exception{
        String password="Synthetic-checkout-password-8";jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",passwords.encode(password),owner.id());
        add(owner,product,2);var request=input(quote(owner));var order=checkout.checkout(owner,request);
        var rounds=new ArrayList<Map<String,Object>>();rounds.add(CheckoutProcessProbe.run(json,owner.getUsername(),password,request,order,1));
        // Test-only clock simulation; never wait or backdate a real user's order.
        var expiredAt=LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1).withNano(0);
        jdbc.update("UPDATE orders SET created_at=?,expires_at=? WHERE public_id=?",expiredAt.minusMinutes(15),expiredAt,order.order_id());
        jdbc.update("UPDATE stock_reservations SET held_at=?,expires_at=? WHERE order_id=(SELECT id FROM orders WHERE public_id=?)",expiredAt.minusMinutes(15),expiredAt,order.order_id());
        jdbc.update("UPDATE payment_attempts SET expires_at=? WHERE order_id=(SELECT id FROM orders WHERE public_id=?)",expiredAt,order.order_id());
        rounds.add(CheckoutProcessProbe.run(json,owner.getUsername(),password,request,new CheckoutService.OrderView(order.order_id(),order.amount_vnd(),order.expires_at(),"EXPIRED","NOT_STARTED"),2));
        assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM orders")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM payment_events")).isEqualTo(1);assertThat(carts.view(new CartOwner(owner,null)).items()).isEmpty();
        var jar=java.nio.file.Path.of("target/web-platform-0.0.1-SNAPSHOT.jar");var hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(jar)));
        var proof=Map.of("time_utc",Instant.now().toString(),"jar_sha256",hash,"layer","REAL packaged HTTP/MySQL test; synthetic core hold and seeded past deadline; no provider","rounds",rounds,"one_order",true,"one_release",true,"no_cart_restore",true,"result","PASS");
        java.nio.file.Files.writeString(java.nio.file.Path.of("docs/verification/evidence/2026-10-09-W15/process-replay-"+UUID.randomUUID()+".json"),json.writeValueAsString(proof),java.nio.file.StandardOpenOption.CREATE_NEW);
    }
}
