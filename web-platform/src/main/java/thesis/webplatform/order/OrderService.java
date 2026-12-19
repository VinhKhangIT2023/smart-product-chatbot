package thesis.webplatform.order;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.checkout.CheckoutRequestException;
import thesis.webplatform.payment.PaymentTransitions;

@Service
public class OrderService {
    public record Summary(String order_id,String amount_vnd,String created_at,String expires_at,String payment_state,String fulfillment_state) {}
    public enum PaymentResultState { WAITING, SUCCEEDED, FAILED, EXCEPTION }
    public record PaymentResult(String order_id,String amount_vnd,PaymentResultState state) {}
    public record Page(int page,int size,String total,List<Summary> items) {}
    public record Item(String product_id,String title,JsonNode attributes,String quantity,String unit_price_vnd,String line_total_vnd,String pricing_mode,String fx_snapshot_id) {}
    public record Detail(String order_id,String amount_vnd,String created_at,String expires_at,String payment_state,String fulfillment_state,boolean late_success,String recipient_name,String recipient_phone,String recipient_address,List<Item> items) {
        @Override public String toString(){return "OrderDetail[private recipient redacted]";}
    }
    public record ExceptionEntry(String order_id,String reference,String amount_vnd,String updated_at,String reconciliation_state,String reason) {}
    public record Exceptions(int page,int size,String total,List<ExceptionEntry> items) {}
    private record Selection(long total,List<String> ids) {}
    private final JdbcTemplate jdbc;
    private final PaymentTransitions payments;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    public OrderService(JdbcTemplate jdbc,PaymentTransitions payments,ObjectMapper json,PlatformTransactionManager transactions) {
        this.jdbc=jdbc;this.payments=payments;this.json=json;this.tx=new TransactionTemplate(transactions);
    }
    public Page list(AccountPrincipal account,int page,int size) {
        OrderInput.page(page,size);
        var selection=tx.execute(status->{
            authorize(account,false);
            long total=jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE account_id=?",Long.class,account.id());
            var ids=jdbc.queryForList("SELECT public_id FROM orders WHERE account_id=? ORDER BY id DESC LIMIT ? OFFSET ?",String.class,account.id(),size,(long)page*size);
            return new Selection(total,ids);
        });
        // Each detail owns one transaction. Never hold two orders' stock locks across a page:
        // a callback on the second order could wait on stock held while we wait on its attempt.
        var summaries=new ArrayList<Summary>();
        for(String id:selection.ids()) {
            var detail=detail(account,id);
            summaries.add(new Summary(id,detail.amount_vnd(),detail.created_at(),detail.expires_at(),detail.payment_state(),detail.fulfillment_state()));
        }
        return new Page(page,size,Long.toString(selection.total()),List.copyOf(summaries));
    }
    public Detail detail(AccountPrincipal account,String id) {
        OrderInput.uuid(id);
        return tx.execute(status->{
            authorize(account,false);
            var current=payments.readAndExpire(account.id(),id);
            var items=jdbc.query("SELECT oi.product_public_id,oi.title,oi.attributes,oi.quantity,oi.unit_price_vnd,oi.line_total_vnd,oi.pricing_mode,fx.public_id FROM order_items oi LEFT JOIN fx_snapshots fx ON fx.id=oi.fx_snapshot_id WHERE oi.order_id=(SELECT id FROM orders WHERE public_id=? AND account_id=?) ORDER BY oi.product_id",
                (r,n)->new Item(r.getString(1),r.getString(2),json.readTree(r.getString(3)),Long.toString(r.getLong(4)),r.getBigDecimal(5).toPlainString(),r.getBigDecimal(6).toPlainString(),r.getString(7),r.getString(8)),id,account.id());
            return jdbc.queryForObject("SELECT created_at,late_success,recipient_name,recipient_phone,recipient_address FROM orders WHERE public_id=? AND account_id=?",
                (r,n)->new Detail(id,current.amountVnd(),utc(r.getObject(1,LocalDateTime.class)),current.expiresAt(),current.paymentState(),current.fulfillmentState(),r.getBoolean(2),r.getString(3),r.getString(4),r.getString(5),List.copyOf(items)),id,account.id());
        });
    }
    public PaymentResult paymentResult(AccountPrincipal account,String id) {
        OrderInput.uuid(id);
        return tx.execute(status->{
            authorize(account,false);
            var rows=jdbc.query("SELECT total_vnd,payment_state,fulfillment_state FROM orders WHERE public_id=? AND account_id=?",
                (row,index)->{
                    var state=switch(row.getString("payment_state")){
                        case "FAILED" -> PaymentResultState.FAILED;
                        case "SUCCEEDED" -> "READY".equals(row.getString("fulfillment_state"))
                            ?PaymentResultState.SUCCEEDED:PaymentResultState.EXCEPTION;
                        default -> PaymentResultState.WAITING;
                    };
                    return new PaymentResult(id,row.getBigDecimal("total_vnd").toPlainString(),state);
                },id,account.id());
            return rows.stream().findFirst().orElseThrow(()->new CheckoutRequestException(
                404,"ORDER_NOT_FOUND","Không tìm thấy đơn thuộc tài khoản của bạn."));
        });
    }
    public PaymentTransitions.Cancellation cancel(AccountPrincipal account,String id) {
        OrderInput.uuid(id);
        return tx.execute(status->{authorize(account,false);return payments.cancel(account.id(),id);});
    }
    public Exceptions exceptions(AccountPrincipal account,int page,int size) {
        OrderInput.page(page,size);
        return tx.execute(status->{
            authorize(account,true);
            long total=jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE payment_state='SUCCEEDED' AND fulfillment_state='PAYMENT_EXCEPTION'",Long.class);
            var items=jdbc.query("SELECT o.public_id,pa.txn_ref,o.total_vnd,o.updated_at,COALESCE(j.state,'NOT_QUEUED') FROM orders o JOIN payment_attempts pa ON pa.order_id=o.id LEFT JOIN payment_query_jobs j ON j.attempt_id=pa.id WHERE o.payment_state='SUCCEEDED' AND o.fulfillment_state='PAYMENT_EXCEPTION' ORDER BY o.id DESC LIMIT ? OFFSET ?",
                (r,n)->new ExceptionEntry(r.getString(1),r.getString(2),r.getBigDecimal(3).toPlainString(),utc(r.getObject(4,LocalDateTime.class)),r.getString(5),"Chưa thể lấy đủ hàng còn được phép bán sau khi giữ hàng đã kết thúc."),size,(long)page*size);
            return new Exceptions(page,size,Long.toString(total),List.copyOf(items));
        });
    }
    private void authorize(AccountPrincipal account,boolean admin) {
        if(account==null)throw new CheckoutRequestException(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
        var rows=jdbc.query("SELECT role,locked,email_verified_at IS NOT NULL,must_change_password,security_revision FROM accounts WHERE id=? FOR SHARE",
            (r,n)->new Object[]{r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getLong(5)},account.id());
        if(rows.isEmpty())throw session();var row=rows.get(0);
        if(!account.role().name().equals(row[0])||(boolean)row[1]||!(boolean)row[2]||account.mustChangePassword()!=(boolean)row[3]||account.securityRevision()!=(long)row[4])throw session();
        if((boolean)row[3])throw new CheckoutRequestException(403,"PASSWORD_CHANGE_REQUIRED","Vui lòng đổi mật khẩu trước khi sử dụng đơn hàng.");
        if(admin&&!"ADMIN".equals(row[0]))throw new CheckoutRequestException(403,"ACCESS_DENIED","Bạn không có quyền xem ngoại lệ thanh toán.");
    }
    private static CheckoutRequestException session(){return new CheckoutRequestException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");}
    private static String utc(LocalDateTime value){return value.toInstant(ZoneOffset.UTC).toString();}
}
