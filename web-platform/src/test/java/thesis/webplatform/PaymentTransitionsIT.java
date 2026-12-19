package thesis.webplatform;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.checkout.*;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;
import static thesis.webplatform.payment.PaymentTransitions.*;

/** Real InnoDB transactions and two-connection races, synthetic catalog/notifications only. */
@SpringBootTest
@ActiveProfiles("db-test")
class PaymentTransitionsIT extends CheckoutFixture {
    @Autowired PaymentTransitions engine;
    private CheckoutService.OrderView order(long first,long next){
        add(owner,product,first);if(next>0)add(owner,second,next);
        return checkout.checkout(owner,input(quote(owner)));
    }
    private <T>T at(Instant time,Function<PaymentTransitions,T> action){
        return new TransactionTemplate(transactions).execute(s->action.apply(new PaymentTransitions(jdbc,Clock.fixed(time,ZoneOffset.UTC))));
    }
    private Instant before(CheckoutService.OrderView o){return Instant.parse(o.expires_at()).minusNanos(1000);}
    private Instant deadline(CheckoutService.OrderView o){return Instant.parse(o.expires_at());}
    private VnpayProtocol.Notification notification(CheckoutService.OrderView o,String response,String status){
        return new VnpayProtocol.Notification(o.order_id().replace("-",""),new BigDecimal(o.amount_vnd()).multiply(new BigDecimal("100")).toPlainString(),response,status,"123456789",null);
    }
    private VnpayProtocol.Notification paid(CheckoutService.OrderView o){return notification(o,"00","00");}
    private String state(CheckoutService.OrderView o){return jdbc.queryForObject("SELECT payment_state FROM orders WHERE public_id=?",String.class,o.order_id());}
    private String fulfillment(CheckoutService.OrderView o){return jdbc.queryForObject("SELECT fulfillment_state FROM orders WHERE public_id=?",String.class,o.order_id());}
    private long movements(String kind){return number("SELECT COUNT(*) FROM stock_movements WHERE kind=?",kind);}
    private long onHand(){return number("SELECT SUM(on_hand) FROM inventory");}
    @Test void paidHeldIsOneConsumeEvenDisabledAndPublicationUnavailable(){
        var o=order(2,3);jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",productIds.get(0));
        jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        assertThat(this.<Ack>at(before(o),e->e.applyVerified(paid(o),Source.IPN))).isEqualTo(Ack.APPLIED);
        assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(fulfillment(o)).isEqualTo("READY");
        assertThat(reserved()).isZero();assertThat(onHand()).isEqualTo(15);assertThat(movements("CONSUME")).isEqualTo(2);
        assertThat(this.<Ack>at(before(o),e->e.applyVerified(paid(o),Source.IPN))).isEqualTo(Ack.DUPLICATE);
        assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(notification(o,"24","02"),Source.IPN))).isEqualTo(Ack.DUPLICATE);
        assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(onHand()).isEqualTo(15);assertThat(movements("RELEASE")).isZero();
        assertThat(number("SELECT COUNT(*) FROM payment_events WHERE verified=TRUE")).isEqualTo(2);
    }
    @Test void exactDeadlineReleasesThenReacquiresAndDuplicateNeverConsumesAgain(){
        var o=order(2,3);assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(paid(o),Source.IPN))).isEqualTo(Ack.APPLIED);
        assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(fulfillment(o)).isEqualTo("READY");
        assertThat(number("SELECT late_success FROM orders")).isEqualTo(1);assertThat(onHand()).isEqualTo(15);assertThat(reserved()).isZero();
        assertThat(movements("RELEASE")).isEqualTo(2);assertThat(movements("LATE_CONSUME")).isEqualTo(2);assertThat(movements("CONSUME")).isZero();
        assertThat(jdbc.queryForObject("SELECT state FROM stock_reservations",String.class)).isEqualTo("RELEASED");
        assertThat(this.<Ack>at(deadline(o).plusSeconds(1),e->e.applyVerified(paid(o),Source.IPN))).isEqualTo(Ack.DUPLICATE);
        assertThat(movements("LATE_CONSUME")).isEqualTo(2);
    }
    @Test void lateShortSecondLineCannotPartiallyConsumeFirstLine(){
        var o=order(2,3);at(deadline(o),e->e.readAndExpire(owner.id(),o.order_id()));
        jdbc.update("UPDATE inventory SET on_hand=2 WHERE product_id=?",productIds.get(1));
        assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(paid(o),Source.IPN))).isEqualTo(Ack.APPLIED);
        assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(fulfillment(o)).isEqualTo("PAYMENT_EXCEPTION");
        assertThat(onHand()).isEqualTo(12);assertThat(reserved()).isZero();assertThat(movements("LATE_CONSUME")).isZero();
        assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(paid(o),Source.QUERY))).isEqualTo(Ack.DUPLICATE);
        assertThat(fulfillment(o)).isEqualTo("PAYMENT_EXCEPTION");
    }
    @Test void lateDisabledOrUnpublishedCategoryIsPaidException(){
        var o=order(2,0);at(before(o),e->e.cancel(owner.id(),o.order_id()));
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",productIds.get(0));
        at(before(o),e->e.applyVerified(paid(o),Source.IPN));assertThat(fulfillment(o)).isEqualTo("PAYMENT_EXCEPTION");assertThat(onHand()).isEqualTo(20);
        jdbc.update("UPDATE products SET immediate_disabled=FALSE WHERE id=?",productIds.get(0));
        var next=order(1,0);at(before(next),e->e.cancel(owner.id(),next.order_id()));
        jdbc.update("UPDATE categories SET state='PENDING' WHERE id=?",category);
        at(before(next),e->e.applyVerified(paid(next),Source.IPN));assertThat(fulfillment(next)).isEqualTo("PAYMENT_EXCEPTION");assertThat(movements("LATE_CONSUME")).isZero();
    }
    @Test void failureReleaseOnceThenAuthenticSuccessMaySupersede(){
        var o=order(2,0);var failed=notification(o,"24","02");
        assertThat(this.<Ack>at(before(o),e->e.applyVerified(failed,Source.IPN))).isEqualTo(Ack.APPLIED);
        assertThat(state(o)).isEqualTo("FAILED");assertThat(reserved()).isZero();assertThat(onHand()).isEqualTo(20);
        assertThat(this.<Ack>at(before(o),e->e.applyVerified(failed,Source.IPN))).isEqualTo(Ack.DUPLICATE);
        at(before(o),e->e.applyVerified(paid(o),Source.IPN));assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(onHand()).isEqualTo(18);assertThat(movements("RELEASE")).isEqualTo(1);assertThat(movements("LATE_CONSUME")).isEqualTo(1);
    }
    @Test void unsettledQueryAndContradictoryIpnCannotInventFailure(){
        var o=order(1,0);
        for(String status:List.of("01","04","05","06","07","09"))at(before(o),e->e.applyVerified(notification(o,"00",status),Source.QUERY));
        at(before(o),e->e.applyVerified(notification(o,"00","02"),Source.IPN));
        assertThat(state(o)).isEqualTo("PENDING");assertThat(reserved()).isEqualTo(1);assertThat(movements("RELEASE")).isZero();
        at(before(o),e->e.applyVerified(notification(o,"00","02"),Source.QUERY));assertThat(state(o)).isEqualTo("FAILED");assertThat(reserved()).isZero();
    }
    @Test void unknownOrWrongAmountAtDeadlineCannotMutateOrExpire(){
        var o=order(1,0);var wrong=new VnpayProtocol.Notification(paid(o).reference(),"1","00","00","123",null);
        assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(wrong,Source.IPN))).isEqualTo(Ack.AMOUNT_MISMATCH);
        var missing=new VnpayProtocol.Notification(UUID.randomUUID().toString().replace("-",""),"2500000","00","00","123",null);
        assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(missing,Source.IPN))).isEqualTo(Ack.REFERENCE_NOT_FOUND);
        assertThat(state(o)).isEqualTo("PENDING");assertThat(reserved()).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
    }
    @Test void foreignOwnerIncludingAdminCannotCancelReadOrRelease(){
        var o=order(1,0);
        error("ORDER_NOT_FOUND",()->at(deadline(o),e->e.cancel(other.id(),o.order_id())));
        error("ORDER_NOT_FOUND",()->at(deadline(o),e->e.readAndExpire(admin.id(),o.order_id())));
        error("ORDER_NOT_FOUND",()->at(deadline(o),e->e.readAndExpire(owner.id(),"123")));
        assertThat(reserved()).isEqualTo(1);assertThat(state(o)).isEqualTo("PENDING");assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
    }
    @Test void cancelAtDeadlineCommitsExpiryInsteadOfCancelAndRepeatedWorkerDoesNothing(){
        var o=order(1,0);var cancelled=at(deadline(o),e->e.cancel(owner.id(),o.order_id()));
        assertThat(cancelled.accepted()).isFalse();assertThat(cancelled.order().paymentState()).isEqualTo("EXPIRED");
        assertThat(this.<Boolean>at(deadline(o),e->e.expireReference(paid(o).reference()))).isFalse();
        assertThat(movements("RELEASE")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM payment_events")).isEqualTo(1);assertThat(reserved()).isZero();
    }
    @Test void pendingDuplicateAtDeadlineStillExpiresWithoutCleaner(){
        var o=order(1,0);var pending=notification(o,"00","01");at(before(o),e->e.applyVerified(pending,Source.QUERY));
        assertThat(this.<Ack>at(deadline(o),e->e.applyVerified(pending,Source.QUERY))).isEqualTo(Ack.DUPLICATE);
        assertThat(state(o)).isEqualTo("EXPIRED");assertThat(reserved()).isZero();assertThat(movements("RELEASE")).isEqualTo(1);
    }
    @Test void outerFailureRollsBackAllPaymentInventoryEventsAndCanRetry(){
        var o=order(2,3);
        assertThatThrownBy(()->at(deadline(o),e->{e.applyVerified(paid(o),Source.IPN);throw new IllegalStateException("Synthetic failure after writes");})).isInstanceOf(IllegalStateException.class);
        assertThat(state(o)).isEqualTo("PENDING");assertThat(onHand()).isEqualTo(20);assertThat(reserved()).isEqualTo(5);assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();assertThat(movements("RELEASE")).isZero();
        at(deadline(o),e->e.applyVerified(paid(o),Source.IPN));assertThat(onHand()).isEqualTo(15);assertThat(movements("LATE_CONSUME")).isEqualTo(2);
    }
    @Test void mismatchedItemsAndStockInvariantRollBackEveryLine(){
        var o=order(2,3);jdbc.update("UPDATE reservation_items SET quantity=1 WHERE product_id=?",productIds.get(1));
        assertThatThrownBy(()->at(before(o),e->e.applyVerified(paid(o),Source.IPN))).isInstanceOf(IllegalStateException.class).hasMessage("PAYMENT_STOCK_INVARIANT");
        assertThat(state(o)).isEqualTo("PENDING");assertThat(onHand()).isEqualTo(20);assertThat(reserved()).isEqualTo(5);assertThat(movements("CONSUME")).isZero();
        jdbc.update("UPDATE reservation_items SET quantity=3 WHERE product_id=?",productIds.get(1));jdbc.update("UPDATE inventory SET reserved=2 WHERE product_id=?",productIds.get(1));
        assertThatThrownBy(()->at(before(o),e->e.applyVerified(paid(o),Source.IPN))).isInstanceOf(IllegalStateException.class);
        assertThat(number("SELECT on_hand FROM inventory WHERE product_id=?",productIds.get(0))).isEqualTo(10);assertThat(number("SELECT reserved FROM inventory WHERE product_id=?",productIds.get(0))).isEqualTo(2);assertThat(movements("CONSUME")).isZero();
    }
    @Test void concurrentSameNotificationCommitsOneEventAndOneConsume()throws Exception{
        var o=order(2,3);var results=race(()->engine.applyVerified(paid(o),Source.IPN),()->engine.applyVerified(paid(o),Source.IPN));
        assertThat(results).containsExactlyInAnyOrder(Ack.APPLIED,Ack.DUPLICATE);assertThat(onHand()).isEqualTo(15);assertThat(reserved()).isZero();assertThat(movements("CONSUME")).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM payment_events")).isEqualTo(1);
    }
    @Test void cancelRacesSuccessWithoutDoubleReleaseOrConsume()throws Exception{
        var o=order(2,3);race(()->engine.cancel(owner.id(),o.order_id()),()->engine.applyVerified(paid(o),Source.IPN));
        assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(fulfillment(o)).isEqualTo("READY");assertThat(onHand()).isEqualTo(15);assertThat(reserved()).isZero();assertThat(movements("CONSUME")+movements("LATE_CONSUME")).isEqualTo(2);assertThat(movements("RELEASE")).isIn(0L,2L);
    }
    @Test void expiryRacesLateSuccessWithoutDoubleConsume()throws Exception{
        var o=order(2,3);race(()->at(deadline(o),e->e.expireReference(paid(o).reference())),()->at(deadline(o),e->e.applyVerified(paid(o),Source.IPN)));
        assertThat(state(o)).isEqualTo("SUCCEEDED");assertThat(onHand()).isEqualTo(15);assertThat(reserved()).isZero();assertThat(movements("RELEASE")).isEqualTo(2);assertThat(movements("LATE_CONSUME")).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM payment_events WHERE kind='LOCAL_EXPIRY'")).isEqualTo(1);
    }
    @Test void releasedOrdersCompeteForLastAvailableUnitsAtomically()throws Exception{
        var first=order(1,1);var next=order(1,1);engine.cancel(owner.id(),first.order_id());engine.cancel(owner.id(),next.order_id());
        for(long p:productIds)jdbc.update("UPDATE inventory SET on_hand=1 WHERE product_id=?",p);
        race(()->engine.applyVerified(paid(first),Source.IPN),()->engine.applyVerified(paid(next),Source.IPN));
        assertThat(List.of(fulfillment(first),fulfillment(next))).containsExactlyInAnyOrder("READY","PAYMENT_EXCEPTION");assertThat(state(first)).isEqualTo("SUCCEEDED");assertThat(state(next)).isEqualTo("SUCCEEDED");assertThat(onHand()).isZero();assertThat(reserved()).isZero();assertThat(movements("LATE_CONSUME")).isEqualTo(2);
    }
    private List<Object> race(Callable<?> a,Callable<?> b)throws Exception{
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{Future<?> first=pool.submit(()->{start.await();return a.call();});Future<?> next=pool.submit(()->{start.await();return b.call();});start.countDown();return List.of(first.get(20,TimeUnit.SECONDS),next.get(20,TimeUnit.SECONDS));}finally{pool.shutdownNow();}
    }
    @Test void duplicateIsCurrentEvenWhenOuterRepeatableReadSnapshotPredatesWinner()throws Exception{
        var o=order(2,0);var pool=Executors.newSingleThreadExecutor();
        try{new TransactionTemplate(transactions).execute(status->{
            assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
            try{assertThat(pool.submit(()->engine.applyVerified(paid(o),Source.IPN)).get(15,TimeUnit.SECONDS)).isEqualTo(Ack.APPLIED);}catch(Exception error){throw new IllegalStateException(error);}
            assertThat(engine.applyVerified(paid(o),Source.IPN)).isEqualTo(Ack.DUPLICATE);return null;
        });assertThat(onHand()).isEqualTo(18);assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM payment_events")).isEqualTo(1);}finally{pool.shutdownNow();}
    }
}
