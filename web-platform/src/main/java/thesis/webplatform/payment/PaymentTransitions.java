package thesis.webplatform.payment;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import thesis.webplatform.checkout.CheckoutRequestException;

/** One stock/payment transition engine. Provider HTTP and ACK writing belong outside these transactions. */
@Service
public class PaymentTransitions {
    public enum Source { IPN, QUERY }
    public enum Ack { APPLIED, DUPLICATE, REFERENCE_NOT_FOUND, AMOUNT_MISMATCH }
    public record View(String orderId,String amountVnd,String expiresAt,String paymentState,String fulfillmentState) {}
    public record Cancellation(boolean accepted,View order) {}
    public record Payable(String reference,String amountVnd,String createdGmt7,LocalDateTime expiresUtc) {
        @Override public String toString(){return "Payable[redacted]";}
    }
    private record Locked(long attempt,long order,long reservation,long owner,long generation,String publicId,BigDecimal amount,LocalDateTime expires,String payment,String fulfillment,String reservationState) {}
    private record Stock(long product,long quantity,long onHand,long reserved,long version) {}
    private record Attempt(long id,long order,String state,BigDecimal amount,LocalDateTime expires) {}
    private record OrderRow(long id,long owner,long generation,String publicId,BigDecimal amount,LocalDateTime expires,String payment,String fulfillment) {}
    private record Reservation(long id,String state,LocalDateTime expires) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public PaymentTransitions(JdbcTemplate jdbc,Clock clock){this.jdbc=jdbc;this.clock=clock;}

    /** Resolves a verified browser return without expiring a hold or recording a payment. */
    public Optional<String> orderIdForReturn(VnpayProtocol.Notification notification) {
        var amount=new BigDecimal(notification.wireAmount()).movePointLeft(2);
        return jdbc.query("SELECT o.public_id FROM payment_attempts p JOIN orders o ON o.id=p.order_id WHERE p.txn_ref=? AND p.amount_vnd=?",
            (row,index)->row.getString(1),notification.reference(),amount).stream().findFirst();
    }

    @Transactional
    public View readAndExpire(long owner,String publicId){
        requireTransaction();var order=owned(owner,publicId);return view(expire(order,now()));
    }
    /** Internal gateway use only; the HTTP caller has already checked current account/ownership. */
    @Transactional
    public Optional<Payable> payable(String publicId){
        requireTransaction();
        try{if(publicId==null||!UUID.fromString(publicId).toString().equals(publicId))throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw missing();}
        var order=lock(publicId.replace("-",""));if(order==null)throw missing();
        order=expire(order,now());if(!order.payment().equals("PENDING"))return Optional.empty();
        var created=jdbc.queryForObject("SELECT provider_create_time FROM payment_attempts WHERE id=?",String.class,order.attempt());
        return Optional.of(new Payable(publicId.replace("-",""),order.amount().toPlainString(),created,order.expires()));
    }
    public List<String> expiredCandidates(int limit){
        if(limit<1||limit>100)throw new IllegalArgumentException("PAYMENT_EXPIRY_LIMIT");
        return jdbc.queryForList("SELECT txn_ref FROM payment_attempts WHERE state='PENDING' AND expires_at<=? ORDER BY expires_at,id LIMIT ?",String.class,now(),limit);
    }
    @Transactional
    public Cancellation cancel(long owner,String publicId){
        requireTransaction();var order=owned(owner,publicId);var at=now();order=expire(order,at);
        if(!order.payment().equals("PENDING"))return new Cancellation(false,view(order));
        release(order,at);
        jdbc.update("UPDATE orders SET payment_state='CANCELLED',fulfillment_state='NOT_STARTED',cancelled_at=?,updated_at=? WHERE id=?",at,at,order.order());
        jdbc.update("UPDATE payment_attempts SET state='CANCELLED' WHERE id=?",order.attempt());
        event(order,"CANCEL:"+order.publicId(),"LOCAL_CANCEL",false,at);
        return new Cancellation(true,view(withState(order,"CANCELLED","NOT_STARTED","RELEASED")));
    }
    @Transactional
    public Ack applyVerified(VnpayProtocol.Notification notification,Source source){
        requireTransaction();Objects.requireNonNull(notification);Objects.requireNonNull(source);
        var order=lock(notification.reference());
        if(order==null)return Ack.REFERENCE_NOT_FOUND;
        if(order.amount().multiply(new BigDecimal("100")).compareTo(new BigDecimal(notification.wireAmount()))!=0)return Ack.AMOUNT_MISMATCH;
        var at=now();order=expire(order,at);
        String key=fingerprint(notification,source);
        // A missing-key FOR UPDATE takes a next-key gap lock under MySQL repeatable read.
        // Two different orders can then deadlock inserting events after taking product locks.
        // Claim with the unique INSERT instead; its statement-only duplicate error is handled here.
        if(!claimEvent(order,key,source+"_RECEIVED",at))return Ack.DUPLICATE;
        String kind;
        Ack ack=Ack.APPLIED;
        if(order.payment().equals("SUCCEEDED")){
            kind=source+"_AFTER_SUCCESS";ack=Ack.DUPLICATE;
        }else if(notification.successful()){
            boolean late=order.reservationState().equals("RELEASED");
            if(!late&&!order.reservationState().equals("HELD"))throw invariant();
            var stock=stocks(order);
            boolean ready=!late||eligibleLate(order,stock);
            if(ready)consume(order,stock,late,at);
            jdbc.update("UPDATE orders SET payment_state='SUCCEEDED',fulfillment_state=?,late_success=?,updated_at=? WHERE id=?",ready?"READY":"PAYMENT_EXCEPTION",late,at,order.order());
            jdbc.update("UPDATE payment_attempts SET state='SUCCEEDED',provider_transaction_no=?,succeeded_at=? WHERE id=?",notification.transactionNo(),at,order.attempt());
            kind=source+(ready?(late?"_LATE_SUCCESS":"_SUCCESS"):"_PAYMENT_EXCEPTION");
        }else if(notification.transactionStatus().equals("02")&&(source==Source.QUERY||!notification.responseCode().equals("00"))&&order.payment().equals("PENDING")){
            release(order,at);
            jdbc.update("UPDATE orders SET payment_state='FAILED',fulfillment_state='NOT_STARTED',updated_at=? WHERE id=?",at,order.order());
            jdbc.update("UPDATE payment_attempts SET state='FAILED' WHERE id=?",order.attempt());
            kind=source+"_FAILURE";
        }else{
            // Query success means query processed; unsettled/reversal/fraud statuses do not prove failed payment.
            kind=source+"_NO_TRANSITION";
        }
        jdbc.update("UPDATE payment_events SET kind=?,provider_response_code=?,transaction_status=?,provider_transaction_no=?,provider_paid_at=? WHERE event_key=? AND attempt_id=?",kind,notification.responseCode(),notification.transactionStatus(),notification.transactionNo(),notification.paidAt()==null?null:LocalDateTime.ofInstant(notification.paidAt(),ZoneOffset.UTC),key,order.attempt());
        return ack; // Spring commits before the caller writes an IPN ACK.
    }
    @Transactional
    public boolean expireReference(String reference){
        requireTransaction();var order=lock(reference);if(order==null)return false;
        var result=expire(order,now());return !result.payment().equals(order.payment());
    }
    private Locked owned(long owner,String publicId){
        try{if(publicId==null||!UUID.fromString(publicId).toString().equals(publicId))throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw missing();}
        var order=lock(publicId.replace("-",""));if(order==null||order.owner()!=owner)throw missing();return order;
    }
    private Locked lock(String reference){
        var attempts=jdbc.query("SELECT id,order_id,state,amount_vnd,expires_at FROM payment_attempts WHERE txn_ref=? FOR UPDATE",(r,n)->new Attempt(r.getLong(1),r.getLong(2),r.getString(3),r.getBigDecimal(4),r.getObject(5,LocalDateTime.class)),reference);
        if(attempts.isEmpty())return null;
        var attempt=attempts.get(0);
        var order=jdbc.queryForObject("SELECT id,account_id,generation_id,public_id,total_vnd,expires_at,payment_state,fulfillment_state FROM orders WHERE id=? FOR UPDATE",(r,n)->new OrderRow(r.getLong(1),r.getLong(2),r.getLong(3),r.getString(4),r.getBigDecimal(5),r.getObject(6,LocalDateTime.class),r.getString(7),r.getString(8)),attempt.order());
        if(order==null)throw invariant();
        var reservation=jdbc.queryForObject("SELECT id,state,expires_at FROM stock_reservations WHERE order_id=? FOR UPDATE",(r,n)->new Reservation(r.getLong(1),r.getString(2),r.getObject(3,LocalDateTime.class)),order.id());
        if(reservation==null||!attempt.state().equals(order.payment())||attempt.amount().compareTo(order.amount())!=0||!attempt.expires().equals(order.expires())||!reservation.expires().equals(order.expires()))throw invariant();
        return new Locked(attempt.id(),order.id(),reservation.id(),order.owner(),order.generation(),order.publicId(),order.amount(),order.expires(),order.payment(),order.fulfillment(),reservation.state());
    }
    private Locked expire(Locked order,LocalDateTime at){
        if(!order.payment().equals("PENDING")||at.isBefore(order.expires()))return order;
        release(order,at);
        jdbc.update("UPDATE orders SET payment_state='EXPIRED',fulfillment_state='NOT_STARTED',updated_at=? WHERE id=?",at,order.order());
        jdbc.update("UPDATE payment_attempts SET state='EXPIRED' WHERE id=?",order.attempt());
        event(order,"EXPIRY:"+order.publicId(),"LOCAL_EXPIRY",false,at);
        return withState(order,"EXPIRED","NOT_STARTED","RELEASED");
    }
    private void release(Locked order,LocalDateTime at){
        if(!order.reservationState().equals("HELD"))throw invariant();
        for(var s:stocks(order)){
            int changed=jdbc.update("UPDATE inventory SET reserved=reserved-?,stock_version=stock_version+1 WHERE product_id=? AND reserved>=? AND stock_version<9223372036854775807",s.quantity(),s.product(),s.quantity());
            if(changed!=1)throw invariant();
            movement(order,s,"RELEASE",0,-s.quantity(),at);
        }
        jdbc.update("UPDATE stock_reservations SET state='RELEASED',released_at=? WHERE id=?",at,order.reservation());
    }
    private List<Stock> stocks(Locked order){
        var held=jdbc.query("SELECT product_id,quantity FROM reservation_items WHERE reservation_id=? ORDER BY product_id FOR SHARE",(r,n)->new long[]{r.getLong(1),r.getLong(2)},order.reservation());
        var items=jdbc.query("SELECT product_id,quantity FROM order_items WHERE order_id=? ORDER BY product_id FOR SHARE",(r,n)->new long[]{r.getLong(1),r.getLong(2)},order.order());
        if(held.isEmpty()||held.size()!=items.size())throw invariant();
        var stock=new ArrayList<Stock>();
        for(int i=0;i<held.size();i++){
            var row=held.get(i);if(!Arrays.equals(row,items.get(i)))throw invariant();
            jdbc.queryForObject("SELECT id FROM products WHERE id=? FOR UPDATE",Long.class,row[0]);
            var s=jdbc.queryForObject("SELECT on_hand,reserved,stock_version FROM inventory WHERE product_id=? FOR UPDATE",(r,n)->new Stock(row[0],row[1],r.getLong(1),r.getLong(2),r.getLong(3)),row[0]);
            if(s==null||s.version()==Long.MAX_VALUE)throw invariant();stock.add(s);
        }
        return List.copyOf(stock);
    }
    private boolean eligibleLate(Locked order,List<Stock> stock){
        // Frozen eligibility/snapshot price stays locked; current overlay and category may veto a reacquire.
        // No publication lock: IPN continues during SWITCHING, and cannot invert publication→product ordering.
        for(var s:stock){
            if(s.onHand()-s.reserved()<s.quantity())return false;
            var valid=jdbc.queryForObject("SELECT COUNT(*) FROM order_items oi JOIN products p ON p.id=oi.product_id JOIN product_revisions r ON r.id=oi.revision_id JOIN categories c ON c.id=r.category_id JOIN generation_products gp ON gp.generation_id=? AND gp.product_id=oi.product_id AND gp.revision_id=oi.revision_id WHERE oi.order_id=? AND oi.product_id=? AND p.immediate_disabled=FALSE AND c.state='ACTIVE' AND c.archived_at IS NULL AND gp.sellable=TRUE",Long.class,order.generation(),order.order(),s.product());
            if(valid==null||valid!=1)return false;
        }
        return true;
    }
    private void consume(Locked order,List<Stock> stock,boolean late,LocalDateTime at){
        // Eligibility for every row was checked before the first write; failures roll back the entire transition.
        for(var s:stock){
            String sql=late?"UPDATE inventory SET on_hand=on_hand-?,stock_version=stock_version+1 WHERE product_id=? AND on_hand-reserved>=? AND stock_version<9223372036854775807":"UPDATE inventory SET on_hand=on_hand-?,reserved=reserved-?,stock_version=stock_version+1 WHERE product_id=? AND on_hand>=? AND reserved>=? AND stock_version<9223372036854775807";
            int changed=late?jdbc.update(sql,s.quantity(),s.product(),s.quantity()):jdbc.update(sql,s.quantity(),s.quantity(),s.product(),s.quantity(),s.quantity());
            if(changed!=1)throw invariant();
            movement(order,s,late?"LATE_CONSUME":"CONSUME",-s.quantity(),late?0:-s.quantity(),at);
        }
        if(!late)jdbc.update("UPDATE stock_reservations SET state='CONSUMED',consumed_at=? WHERE id=?",at,order.reservation());
    }
    private void movement(Locked order,Stock s,String kind,long onHand,long reserved,LocalDateTime at){
        jdbc.update("INSERT INTO stock_movements(product_id,kind,delta_on_hand,delta_reserved,event_key,occurred_at,order_id,reservation_id) VALUES(?,?,?,?,?,?,?,?)",s.product(),kind,onHand,reserved,kind+":"+order.order()+":"+s.product(),at,order.order(),order.reservation());
    }
    private void event(Locked order,String key,String kind,boolean verified,LocalDateTime at){jdbc.update("INSERT INTO payment_events(attempt_id,event_key,kind,verified,occurred_at) VALUES(?,?,?,?,?)",order.attempt(),key,kind,verified,at);}
    private boolean claimEvent(Locked order,String key,String kind,LocalDateTime at){
        try{event(order,key,kind,true,at);return true;}
        catch(DuplicateKeyException duplicate){
            // Current unique-row read also works when an outer transaction has an older snapshot.
            Long attempt=jdbc.queryForObject("SELECT attempt_id FROM payment_events WHERE event_key=? FOR UPDATE",Long.class,key);
            if(attempt==null||attempt!=order.attempt())throw invariant();
            return false;
        }
    }
    private static String fingerprint(VnpayProtocol.Notification n,Source source){
        String data=n.reference()+"|"+n.wireAmount()+"|"+n.responseCode()+"|"+n.transactionStatus()+"|"+n.transactionNo()+"|"+(n.paidAt()==null?"":n.paidAt());
        try{return source+":"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA256_UNAVAILABLE");}
    }
    private static Locked withState(Locked o,String payment,String fulfillment,String reservation){return new Locked(o.attempt(),o.order(),o.reservation(),o.owner(),o.generation(),o.publicId(),o.amount(),o.expires(),payment,fulfillment,reservation);}
    private static View view(Locked o){return new View(o.publicId(),o.amount().toPlainString(),o.expires().toInstant(ZoneOffset.UTC).toString(),o.payment(),o.fulfillment());}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS),ZoneOffset.UTC);}
    private static IllegalStateException invariant(){return new IllegalStateException("PAYMENT_STOCK_INVARIANT");}
    private static CheckoutRequestException missing(){return new CheckoutRequestException(404,"ORDER_NOT_FOUND","Không tìm thấy đơn thuộc tài khoản của bạn.");}
    private static void requireTransaction(){if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("PAYMENT_TRANSACTION_REQUIRED");}
}
