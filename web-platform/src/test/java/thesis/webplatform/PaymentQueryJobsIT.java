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

@SpringBootTest
@ActiveProfiles("db-test")
class PaymentQueryJobsIT extends CheckoutFixture {
    @Autowired PaymentTransitions engine;
    @Autowired PaymentQueryJobs jobs;
    private CheckoutService.OrderView held(){add(owner,product,2);return checkout.checkout(owner,input(quote(owner)));}
    private PaymentQueryJobs.Candidate candidate(){return jdbc.queryForObject("SELECT id,attempt_id FROM payment_query_jobs",(r,n)->new PaymentQueryJobs.Candidate(r.getLong(1),r.getLong(2)));}
    private Instant due(){return jdbc.queryForObject("SELECT next_at FROM payment_query_jobs",(r,n)->r.getObject(1,LocalDateTime.class).toInstant(ZoneOffset.UTC));}
    private <T>T at(Instant instant,Function<PaymentQueryJobs,T> action){return new TransactionTemplate(transactions).execute(s->action.apply(new PaymentQueryJobs(jdbc,Clock.fixed(instant,ZoneOffset.UTC),new PaymentTransitions(jdbc,Clock.fixed(instant,ZoneOffset.UTC)))));}
    private VnpayQueryResponseParser.Result paid(CheckoutService.OrderView o){return new VnpayQueryResponseParser.Result("00",new VnpayProtocol.Notification(o.order_id().replace("-",""),new BigDecimal(o.amount_vnd()).multiply(new BigDecimal("100")).toPlainString(),"00","00","123456789",null));}
    @Test void checkoutEnqueuesAtomicJobAndClaimCapturesLockedSnapshot(){
        var o=held();assertThat(number("SELECT COUNT(*) FROM payment_query_jobs")).isEqualTo(1);var next=due();var candidate=candidate();assertThat(this.<Optional<PaymentQueryJobs.Claim>>at(next.minusNanos(1000),j->j.claim(candidate))).isEmpty();
        var claim=at(next,j->j.claim(candidate)).orElseThrow();assertThat(claim.request().reference()).isEqualTo(o.order_id().replace("-",""));assertThat(claim.request().amountVnd()).isEqualTo("50000");assertThat(claim.request().requestId()).matches("[a-z0-9]{32}");assertThat(claim.toString()).doesNotContain(claim.token(),claim.request().requestId());assertThat(number("SELECT attempts FROM payment_query_jobs")).isEqualTo(1);
        assertThat(this.<Optional<PaymentQueryJobs.Claim>>at(next,j->j.claim(candidate))).isEmpty();
    }
    @Test void querySuccessUsesCommonEngineAndFinishesLeaseOnlyAfterCommit(){
        var o=held();var next=due();var claim=at(next,j->j.claim(candidate())).orElseThrow();
        assertThat(this.<Boolean>at(next.plusSeconds(1),j->j.finish(claim,paid(o),null))).isTrue();
        assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("SUCCEEDED");assertThat(reserved()).isZero();assertThat(number("SELECT SUM(on_hand) FROM inventory")).isEqualTo(18);assertThat(jdbc.queryForObject("SELECT state FROM payment_query_jobs",String.class)).isEqualTo("DONE");
        assertThat(number("SELECT COUNT(*) FROM payment_events WHERE kind='QUERY_SUCCESS' AND verified=TRUE AND provider_response_code='00' AND transaction_status='00' AND provider_transaction_no='123456789'")).isEqualTo(1);
        assertThat(this.<Boolean>at(next.plusSeconds(1),j->j.finish(claim,paid(o),null))).isFalse();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='CONSUME'")).isEqualTo(1);
    }
    @Test void exactLeaseDeadlineFencesOldResponseAndTakeoverGeneratesNewRequest(){
        var o=held();var next=due();var old=at(next,j->j.claim(candidate())).orElseThrow();var lease=next.plusSeconds(90);
        assertThat(this.<Boolean>at(lease,j->j.finish(old,paid(o),null))).isFalse();var newer=at(lease,j->j.claim(candidate())).orElseThrow();assertThat(newer.revision()).isEqualTo(old.revision()+1);assertThat(newer.token()).isNotEqualTo(old.token());assertThat(newer.request().requestId()).isNotEqualTo(old.request().requestId());
        assertThat(this.<Boolean>at(lease.plusSeconds(1),j->j.finish(old,paid(o),null))).isFalse();assertThat(reserved()).isEqualTo(2);assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
        assertThat(this.<Boolean>at(lease.plusSeconds(1),j->j.finish(newer,paid(o),null))).isTrue();assertThat(reserved()).isZero();
    }
    @Test void networkFailureSchedulesBackoffWithoutInventingPaymentFailure(){
        var o=held();var next=due();var claim=at(next,j->j.claim(candidate())).orElseThrow();at(next,j->j.finish(claim,null,"VNPAY_QUERY_TIMEOUT"));
        assertThat(due()).isEqualTo(next.plusSeconds(300));assertThat(jdbc.queryForObject("SELECT last_code FROM payment_query_jobs",String.class)).isEqualTo("VNPAY_QUERY_TIMEOUT");assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("PENDING");assertThat(reserved()).isEqualTo(2);
        var second=at(due(),j->j.claim(candidate())).orElseThrow();var dueAgain=due();at(dueAgain,j->j.finish(second,new VnpayQueryResponseParser.Result("91",null),null));assertThat(due()).isEqualTo(dueAgain.plusSeconds(900));assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();
    }
    @Test void cancelAndExpiryRemainReconcilableButPaidAttemptSkipsNetwork(){
        var o=held();engine.cancel(owner.id(),o.order_id());var claim=at(due(),j->j.claim(candidate())).orElseThrow();at(due(),j->j.finish(claim,paid(o),null));assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("SUCCEEDED");assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='LATE_CONSUME'")).isEqualTo(1);
        var next=held();engine.applyVerified(paid(next).notification(),PaymentTransitions.Source.IPN);
        var c=jdbc.queryForObject("SELECT j.id,j.attempt_id FROM payment_query_jobs j JOIN payment_attempts pa ON pa.id=j.attempt_id WHERE pa.txn_ref=?",(r,n)->new PaymentQueryJobs.Candidate(r.getLong(1),r.getLong(2)),next.order_id().replace("-",""));
        Instant queued=jdbc.queryForObject("SELECT next_at FROM payment_query_jobs WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class).toInstant(ZoneOffset.UTC),c.job());assertThat(this.<Optional<PaymentQueryJobs.Claim>>at(queued,j->j.claim(c))).isEmpty();assertThat(number("SELECT attempts FROM payment_query_jobs WHERE id=?",c.job())).isZero();assertThat(jdbc.queryForObject("SELECT state FROM payment_query_jobs WHERE id=?",String.class,c.job())).isEqualTo("DONE");
    }
    @Test void lastAttemptAndWallDeadlineEndAsUnresolvedNeverFailed(){
        var o=held();jdbc.update("UPDATE payment_query_jobs SET attempts=7");var next=due();var claim=at(next,j->j.claim(candidate())).orElseThrow();at(next,j->j.finish(claim,null,"VNPAY_QUERY_TIMEOUT"));assertThat(jdbc.queryForObject("SELECT state FROM payment_query_jobs",String.class)).isEqualTo("EXHAUSTED");assertThat(this.<Optional<PaymentQueryJobs.Claim>>at(next,j->j.claim(candidate()))).isEmpty();assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("PENDING");
        jdbc.update("UPDATE payment_query_jobs SET attempts=0,state='QUEUED'");var end=jdbc.queryForObject("SELECT deadline FROM payment_query_jobs",(r,n)->r.getObject(1,LocalDateTime.class).toInstant(ZoneOffset.UTC));assertThat(this.<Optional<PaymentQueryJobs.Claim>>at(end,j->j.claim(candidate()))).isEmpty();assertThat(number("SELECT attempts FROM payment_query_jobs")).isZero();
        // The reconciliation budget ends after the hold deadline: expiry must release stock,
        // while its local event remains distinct from a verified provider payment proof.
        assertThat(number("SELECT COUNT(*) FROM payment_events WHERE kind='LOCAL_EXPIRY' AND verified=FALSE")).isEqualTo(1);
        assertThat(number("SELECT COUNT(*) FROM payment_events WHERE verified=TRUE")).isZero();
        assertThat(jdbc.queryForObject("SELECT payment_state FROM orders",String.class)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT state FROM payment_attempts",String.class)).isEqualTo("EXPIRED");
        assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);
    }
    @Test void outerRollbackDoesNotKeepPaidOrJobDone(){
        var o=held();var next=due();var claim=at(next,j->j.claim(candidate())).orElseThrow();assertThatThrownBy(()->at(next,j->{j.finish(claim,paid(o),null);throw new IllegalStateException("Synthetic post-apply failure");})).isInstanceOf(IllegalStateException.class);assertThat(reserved()).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT state FROM payment_query_jobs",String.class)).isEqualTo("RUNNING");assertThat(number("SELECT COUNT(*) FROM payment_events")).isZero();at(next,j->j.finish(claim,paid(o),null));assertThat(reserved()).isZero();
    }
    @Test void concurrentClaimsOnlyOneOwnerAndIpnCanRaceQueryFinish()throws Exception{
        var o=held();var next=due();var candidate=candidate();var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var a=pool.submit(()->{start.await();return at(next,j->j.claim(candidate));});var b=pool.submit(()->{start.await();return at(next,j->j.claim(candidate));});start.countDown();var values=List.of(a.get(15,TimeUnit.SECONDS),b.get(15,TimeUnit.SECONDS));assertThat(values.stream().filter(Optional::isPresent).count()).isEqualTo(1);var claim=values.stream().flatMap(Optional::stream).findFirst().orElseThrow();
            var barrier=new CountDownLatch(1);var ipn=pool.submit(()->{barrier.await();return engine.applyVerified(paid(o).notification(),PaymentTransitions.Source.IPN);});var query=pool.submit(()->{barrier.await();return at(next,j->j.finish(claim,paid(o),null));});barrier.countDown();ipn.get(15,TimeUnit.SECONDS);assertThat(query.get(15,TimeUnit.SECONDS)).isTrue();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='CONSUME'")).isEqualTo(1);assertThat(reserved()).isZero();assertThat(checkout.view(owner,o.order_id()).payment_state()).isEqualTo("SUCCEEDED");
        }finally{pool.shutdownNow();}
    }
    @Test void unsafeFailureCodeAndCrossJobSnapshotCannotApply(){var o=held();var next=due();var claim=at(next,j->j.claim(candidate())).orElseThrow();assertThatThrownBy(()->at(next,j->j.finish(claim,null,"raw-private-provider-text"))).hasMessage("VNPAY_QUERY_FINISH_INPUT_INVALID");var wrong=new PaymentQueryJobs.Claim(claim.job(),claim.attempt(),claim.revision(),"bad",claim.request());assertThat(this.<Boolean>at(next,j->j.finish(wrong,paid(o),null))).isFalse();assertThat(reserved()).isEqualTo(2);}
    @Test void queryTimeoutCrossingDeadlineStillReleasesWithoutCleanerOrOwnerRead(){
        var o=held();var expiry=Instant.parse(o.expires_at());var start=expiry.minusSeconds(5);
        jdbc.update("UPDATE payment_query_jobs SET next_at=?",LocalDateTime.ofInstant(start,ZoneOffset.UTC));
        var claim=at(start,j->j.claim(candidate())).orElseThrow();assertThat(reserved()).isEqualTo(2);
        at(expiry,j->j.finish(claim,null,"VNPAY_QUERY_TIMEOUT"));
        assertThat(jdbc.queryForObject("SELECT payment_state FROM orders",String.class)).isEqualTo("EXPIRED");assertThat(reserved()).isZero();assertThat(number("SELECT COUNT(*) FROM stock_movements WHERE kind='RELEASE'")).isEqualTo(1);assertThat(number("SELECT COUNT(*) FROM payment_events WHERE verified=TRUE")).isZero();
    }
}
