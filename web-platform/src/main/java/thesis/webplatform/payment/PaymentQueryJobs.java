package thesis.webplatform.payment;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable lease/fencing around querydr; network runs between claim and finish, outside both TXs. */
@Service
public class PaymentQueryJobs {
    public record Candidate(long job,long attempt) {}
    public record Claim(long job,long attempt,long revision,String token,VnpayQueryClient.Request request){@Override public String toString(){return "QueryClaim[redacted]";}}
    private record Attempt(String reference,String amount,String originalCreate,String state) {}
    private record Job(long attempt,String state,int attempts,long revision,LocalDateTime next,LocalDateTime deadline,String token,LocalDateTime lease,String request) {}
    private static final Set<String> ERRORS=Set.of("VNPAY_QUERY_REQUEST_INVALID","VNPAY_QUERY_SIZE_INVALID","VNPAY_QUERY_RESPONSE_INVALID","VNPAY_QUERY_SIGNATURE_INVALID","VNPAY_QUERY_CORRELATION_INVALID","VNPAY_QUERY_AMOUNT_INVALID","VNPAY_QUERY_TYPE_UNSUPPORTED","VNPAY_QUERY_STATUS_UNSUPPORTED","VNPAY_QUERY_RATE_LIMITED","VNPAY_QUERY_HTTP_FAILURE","VNPAY_QUERY_CONTENT_TYPE_INVALID","VNPAY_QUERY_TIMEOUT","VNPAY_QUERY_INTERRUPTED","VNPAY_QUERY_NETWORK_FAILURE","VNPAY_QUERY_WORKER_FAILURE");
    private static final long[] BACKOFF_MINUTES={5,15,30,60,120,240,480};
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final PaymentTransitions transitions;
    public PaymentQueryJobs(JdbcTemplate jdbc,Clock clock,PaymentTransitions transitions){this.jdbc=jdbc;this.clock=clock;this.transitions=transitions;}
    public List<Candidate> candidates(int limit){
        if(limit<1||limit>100)throw new IllegalArgumentException("VNPAY_QUERY_LIMIT");
        return jdbc.query("SELECT id,attempt_id FROM payment_query_jobs WHERE (state='QUEUED' AND next_at<=?) OR (state='RUNNING' AND (lease_until<=? OR deadline<=?)) ORDER BY next_at,id LIMIT ?",(r,n)->new Candidate(r.getLong(1),r.getLong(2)),now(),now(),now(),limit);
    }
    /** Stable opt-in boundary: legacy jobs are not admitted by a demo restart. */
    public List<Candidate> candidatesAfterAttempt(long baseline,int limit){
        if(baseline<0||limit<1||limit>100)throw new IllegalArgumentException("VNPAY_QUERY_SCOPE_INVALID");
        return jdbc.query("SELECT id,attempt_id FROM payment_query_jobs WHERE attempt_id>? AND ((state='QUEUED' AND next_at<=?) OR (state='RUNNING' AND (lease_until<=? OR deadline<=?))) ORDER BY next_at,id LIMIT ?",(r,n)->new Candidate(r.getLong(1),r.getLong(2)),baseline,now(),now(),now(),limit);
    }
    @Transactional
    public Optional<Claim> claim(Candidate candidate){
        return claim(candidate, null, false);
    }
    /** Explicit local operator: one exact order/revision, including paid verification, never a queue scan. */
    @Transactional
    public Optional<Claim> claimSelected(String orderId,long expectedRevision){
        if(orderId==null||!UUID.fromString(orderId).toString().equals(orderId)||expectedRevision<0)throw new IllegalArgumentException("VNPAY_QUERY_SELECTION_INVALID");
        var candidates=jdbc.query("SELECT j.id,j.attempt_id FROM payment_query_jobs j JOIN payment_attempts a ON a.id=j.attempt_id JOIN orders o ON o.id=a.order_id WHERE o.public_id=?",(r,n)->new Candidate(r.getLong(1),r.getLong(2)),orderId);
        return candidates.isEmpty()?Optional.empty():claim(candidates.get(0),expectedRevision,true);
    }
    private Optional<Claim> claim(Candidate candidate,Long expectedRevision,boolean verifyPaid){
        requireTransaction();var attempt=attempt(candidate.attempt());var job=job(candidate.job());var at=now();
        if(job==null||attempt==null||job.attempt()!=candidate.attempt())return Optional.empty();
        if(expectedRevision!=null&&job.revision()!=expectedRevision||!due(job,at))return Optional.empty();
        transitions.expireReference(attempt.reference());
        if(!verifyPaid&&attempt.state().equals("SUCCEEDED")){end(candidate.job(),"DONE","PAYMENT_CONFIRMED",at);return Optional.empty();}
        if(job.attempts()>=8||!at.isBefore(job.deadline())){end(candidate.job(),"EXHAUSTED","VNPAY_QUERY_BUDGET_EXHAUSTED",at);return Optional.empty();}
        if(job.revision()==Long.MAX_VALUE)throw new IllegalStateException("VNPAY_QUERY_REVISION_LIMIT");
        String token=UUID.randomUUID().toString(),request=UUID.randomUUID().toString().replace("-","");
        jdbc.update("UPDATE payment_query_jobs SET state='RUNNING',attempts=attempts+1,revision=revision+1,lease_token=?,lease_until=?,request_id=?,updated_at=? WHERE id=?",token,at.plusSeconds(90),request,at,candidate.job());
        return Optional.of(new Claim(candidate.job(),candidate.attempt(),job.revision()+1,token,new VnpayQueryClient.Request(request,attempt.reference(),attempt.amount(),attempt.originalCreate())));
    }
    @Transactional
    public boolean finish(Claim claim,VnpayQueryResponseParser.Result response,String failureCode){
        requireTransaction();var attempt=attempt(claim.attempt());var job=job(claim.job());var at=now();
        if(attempt==null||job==null||job.attempt()!=claim.attempt()||!job.state().equals("RUNNING")||job.revision()!=claim.revision()||!Objects.equals(job.token(),claim.token())||!Objects.equals(job.request(),claim.request().requestId())||!at.isBefore(job.lease()))return false;
        if(response==null&&!ERRORS.contains(failureCode)||response!=null&&failureCode!=null)throw new IllegalArgumentException("VNPAY_QUERY_FINISH_INPUT_INVALID");
        // Local deadline is independent of whether querydr returned a usable payment proof.
        transitions.expireReference(attempt.reference());
        String code=response==null?failureCode:response.notification()==null?"VNPAY_QUERY_LOOKUP_FAILURE":"VNPAY_QUERY_UNSETTLED";
        boolean paid=attempt.state().equals("SUCCEEDED");
        if(response!=null&&response.notification()!=null){
            // The parser already verified signature/reference/amount. Recheck the stored snapshot in engine.
            var ack=transitions.applyVerified(response.notification(),PaymentTransitions.Source.QUERY);
            if(ack==PaymentTransitions.Ack.AMOUNT_MISMATCH)code="VNPAY_QUERY_AMOUNT_INVALID";
            else if(ack==PaymentTransitions.Ack.REFERENCE_NOT_FOUND)code="VNPAY_QUERY_CORRELATION_INVALID";
            paid="SUCCEEDED".equals(jdbc.queryForObject("SELECT state FROM payment_attempts WHERE id=?",String.class,claim.attempt()));
        }
        if(paid){end(claim.job(),"DONE","PAYMENT_CONFIRMED",at);return true;}
        if(job.attempts()>=8||!at.isBefore(job.deadline())){end(claim.job(),"EXHAUSTED",code,at);return true;}
        var next=at.plusMinutes(BACKOFF_MINUTES[job.attempts()-1]);if(next.isAfter(job.deadline()))next=job.deadline();
        jdbc.update("UPDATE payment_query_jobs SET state='QUEUED',lease_token=NULL,lease_until=NULL,next_at=?,last_code=?,updated_at=? WHERE id=?",next,code,at,claim.job());return true;
    }
    private Attempt attempt(long id){var rows=jdbc.query("SELECT txn_ref,amount_vnd,provider_create_time,state FROM payment_attempts WHERE id=? FOR UPDATE",(r,n)->new Attempt(r.getString(1),r.getBigDecimal(2).toPlainString(),r.getString(3),r.getString(4)),id);return rows.isEmpty()?null:rows.get(0);}
    private Job job(long id){var rows=jdbc.query("SELECT attempt_id,state,attempts,revision,next_at,deadline,lease_token,lease_until,request_id FROM payment_query_jobs WHERE id=? FOR UPDATE",(r,n)->new Job(r.getLong(1),r.getString(2),r.getInt(3),r.getLong(4),r.getObject(5,LocalDateTime.class),r.getObject(6,LocalDateTime.class),r.getString(7),r.getObject(8,LocalDateTime.class),r.getString(9)),id);return rows.isEmpty()?null:rows.get(0);}
    private static boolean due(Job job,LocalDateTime at){return job.state().equals("QUEUED")&&!at.isBefore(job.next())||job.state().equals("RUNNING")&&(!at.isBefore(job.lease())||!at.isBefore(job.deadline()));}
    private void end(long id,String state,String code,LocalDateTime at){jdbc.update("UPDATE payment_query_jobs SET state=?,lease_token=NULL,lease_until=NULL,last_code=?,updated_at=? WHERE id=?",state,code,at,id);}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS),ZoneOffset.UTC);}
    private static void requireTransaction(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("VNPAY_QUERY_TRANSACTION_REQUIRED");}
}
