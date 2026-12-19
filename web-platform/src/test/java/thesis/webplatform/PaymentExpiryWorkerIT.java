package thesis.webplatform;

import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.checkout.*;
import static org.assertj.core.api.Assertions.*;

/** Actual scheduled background release with no owner read, gateway or provider request. */
@SpringBootTest
@ActiveProfiles("db-test")
@TestPropertySource(properties="thesis.payment.expiry-enabled=true")
class PaymentExpiryWorkerIT extends CheckoutFixture {
    @Autowired ApplicationContext context;
    @Test void scheduledExpiryWorksWithoutMerchantAndLeavesCartEmpty()throws Exception{
        assertThat(context.getBeansOfType(CheckoutPaymentGateway.class)).isEmpty();add(owner,product,2);var o=checkout.checkout(owner,input(quote(owner)));
        var deadline=LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1).withNano(0);
        new TransactionTemplate(transactions).execute(s->{jdbc.update("UPDATE orders SET created_at=?,expires_at=? WHERE public_id=?",deadline.minusMinutes(15),deadline,o.order_id());jdbc.update("UPDATE stock_reservations SET held_at=?,expires_at=? WHERE order_id=(SELECT id FROM orders WHERE public_id=?)",deadline.minusMinutes(15),deadline,o.order_id());jdbc.update("UPDATE payment_attempts SET expires_at=? WHERE txn_ref=?",deadline,o.order_id().replace("-",""));return null;});
        long stop=System.nanoTime()+Duration.ofSeconds(20).toNanos();
        while(!"EXPIRED".equals(jdbc.queryForObject("SELECT payment_state FROM orders WHERE public_id=?",String.class,o.order_id()))&&System.nanoTime()<stop)Thread.sleep(100);
        assertThat(jdbc.queryForObject("SELECT payment_state FROM orders",String.class)).isEqualTo("EXPIRED");assertThat(reserved()).isZero();assertThat(number("SELECT SUM(on_hand) FROM inventory")).isEqualTo(20);assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM payment_events WHERE kind='LOCAL_EXPIRY' AND verified=FALSE")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM cart_items")).isZero();assertThat(number("SELECT attempts FROM payment_query_jobs")).isZero();
    }
}
