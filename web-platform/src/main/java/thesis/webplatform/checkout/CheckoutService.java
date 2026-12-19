package thesis.webplatform.checkout;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.pricing.VndPricing;
import thesis.webplatform.payment.PaymentTransitions;
import org.springframework.beans.factory.annotation.Autowired;

@Service
public class CheckoutService {
    public record QuoteLine(String product_id,String title,String quantity,String revision_id,String unit_price_vnd,String line_total_vnd,String pricing_mode,String fx_snapshot_id) {}
    public record QuoteView(String quote_id,String cart_version,String generation_id,List<QuoteLine> items,String total_vnd,String valid_until,List<String> warnings) {}
    public record OrderView(String order_id,String amount_vnd,String expires_at,String payment_state,String fulfillment_state) {}
    // Internal quote snapshot only. Never returned to the browser or written to logs.
    public record Snapshot(long product,long revision,String publicId,String title,String attributes,long quantity,String unit,String line,String mode,Long fx,String fxPublic,LocalDateTime validUntil) {}
    private record Publication(String state,Long id,String publicId,boolean proven) {}
    private record Cart(long id,long version) {}
    private record Quote(long id,long cart,long version,long generation,String lines,BigDecimal total,LocalDateTime validUntil,Long consumed) {}
    private record Item(long product,String publicId,long quantity) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final PaymentTransitions payments;
    @Autowired
    public CheckoutService(JdbcTemplate jdbc,ObjectMapper json,Clock clock,PaymentTransitions payments){this.jdbc=jdbc;this.json=json;this.clock=clock;this.payments=payments;}
    /** Fixed-clock transaction harnesses use the same transition code without creating a Spring context. */
    public CheckoutService(JdbcTemplate jdbc,ObjectMapper json,Clock clock){this(jdbc,json,clock,new PaymentTransitions(jdbc,clock));}

    @Transactional
    public QuoteView preview(AccountPrincipal account,long expectedVersion) {
        if(expectedVersion<0)throw invalid();
        var pub=publication();authorize(account,true);var cart=cart(account);expected(cart,expectedVersion);gate(pub);
        var lines=snapshot(pub,cart);var total=CheckoutMoney.total(lines.stream().map(s->new BigDecimal(s.line())).toList());
        LocalDateTime until=lines.stream().map(Snapshot::validUntil).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElse(null);
        String id=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO checkout_quotes(public_id,account_id,cart_id,cart_version,generation_id,lines_json,total_vnd,valid_until,created_at) VALUES(?,?,?,?,?,?,?,?,?)",id,account.id(),cart.id(),cart.version(),pub.id(),json.writeValueAsString(lines),total,until,now());
        List<String> warnings=until==null?List.of():List.of("Giá quy đổi sẽ được kiểm lại khi xác nhận đơn.");
        return new QuoteView(id,Long.toString(cart.version()),pub.publicId(),lines.stream().map(s->new QuoteLine(s.publicId(),s.title(),Long.toString(s.quantity()),Long.toString(s.revision()),s.unit(),s.line(),s.mode(),s.fxPublic())).toList(),total.toPlainString(),instant(until),warnings);
    }

    /** Existing receipts are usable without a current cart/catalog or a configured gateway. */
    @Transactional
    public Optional<OrderView> replay(AccountPrincipal account,CheckoutInput input) {
        authorize(account,true);String reference=receipt(account,input,false);
        return reference==null?Optional.empty():Optional.of(viewLocked(account.id(),reference));
    }

    /** Core transaction. HTTP callers must establish a real configured gateway before new holds. */
    @Transactional
    public OrderView checkout(AccountPrincipal account,CheckoutInput input) {
        authorize(account,false);String old=receipt(account,input,false);
        if(old!=null){authorize(account,true);return viewLocked(account.id(),old);}
        // Lock publication before account, as cart and ADMIN product/inventory mutations do.
        // Re-read the receipt with a current locking read after owner serialization: a concurrent
        // winner can have committed after our initial repeatable-read snapshot was established.
        var pub=publication();authorize(account,true);old=receipt(account,input,true);
        if(old!=null)return viewLocked(account.id(),old);
        var cart=cart(account);expected(cart,input.cartVersion());gate(pub);
        var quotes=jdbc.query("SELECT id,cart_id,cart_version,generation_id,lines_json,total_vnd,valid_until,consumed_order_id FROM checkout_quotes WHERE public_id=? AND account_id=? FOR UPDATE",(r,n)->new Quote(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getString(5),r.getBigDecimal(6),r.getObject(7,LocalDateTime.class),(Long)r.getObject(8)),input.quoteId(),account.id());
        if(quotes.isEmpty())throw fail(404,"QUOTE_NOT_FOUND","Không tìm thấy bản xác nhận thuộc tài khoản của bạn.");
        var quote=quotes.get(0);
        if(quote.consumed()!=null)throw fail(409,"QUOTE_CONSUMED","Bản xác nhận này đã được dùng; không tạo thêm đơn.");
        if(quote.cart()!=cart.id()||quote.version()!=cart.version()||quote.generation()!=pub.id()||quote.validUntil()!=null&&now().isAfter(quote.validUntil()))throw changed();
        var lines=snapshot(pub,cart);var saved=List.of(json.readValue(quote.lines(),Snapshot[].class));
        var total=CheckoutMoney.total(lines.stream().map(s->new BigDecimal(s.line())).toList());
        if(!lines.equals(saved)||total.compareTo(quote.total())!=0)throw changed();
        if(cart.version()==Long.MAX_VALUE)throw fail(409,"CART_VERSION_LIMIT","Giỏ chưa thể cập nhật.");
        var created=now();var expires=created.plusMinutes(15);String orderPublic=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) VALUES(?,'CHECKOUT',?,?,?,?,'DONE',?)",scope(account),input.checkoutKey(),payload(input),orderPublic,json.writeValueAsString(Map.of("order_id",orderPublic)),created);
        long operation=jdbc.queryForObject("SELECT id FROM client_operations WHERE owner_scope=? AND kind='CHECKOUT' AND operation_key=?",Long.class,scope(account),input.checkoutKey());
        jdbc.update("INSERT INTO orders(public_id,account_id,generation_id,checkout_operation_id,recipient_name,recipient_phone,recipient_address,total_vnd,created_at,expires_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",orderPublic,account.id(),pub.id(),operation,input.recipientName(),input.recipientPhone(),input.recipientAddress(),total,created,expires,created);
        long order=jdbc.queryForObject("SELECT id FROM orders WHERE public_id=?",Long.class,orderPublic);
        jdbc.update("INSERT INTO stock_reservations(order_id,held_at,expires_at) VALUES(?,?,?)",order,created,expires);
        long reservation=jdbc.queryForObject("SELECT id FROM stock_reservations WHERE order_id=?",Long.class,order);
        for(var s:lines){
            jdbc.update("INSERT INTO order_items(order_id,product_id,revision_id,product_public_id,title,attributes,quantity,unit_price_vnd,line_total_vnd,pricing_mode,fx_snapshot_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)",order,s.product(),s.revision(),s.publicId(),s.title(),s.attributes(),s.quantity(),new BigDecimal(s.unit()),new BigDecimal(s.line()),s.mode(),s.fx());
            jdbc.update("INSERT INTO reservation_items(reservation_id,product_id,quantity) VALUES(?,?,?)",reservation,s.product(),s.quantity());
            int changed=jdbc.update("UPDATE inventory SET reserved=reserved+?,stock_version=stock_version+1 WHERE product_id=? AND on_hand-reserved>=? AND stock_version<9223372036854775807",s.quantity(),s.product(),s.quantity());
            if(changed!=1)throw fail(409,"STOCK_SHORTAGE","Không đủ hàng cho toàn bộ giỏ; đơn chưa được tạo.");
            movement(order,reservation,s.product(),s.quantity(),"HOLD",created);
        }
        String txn=orderPublic.replace("-","");
        String providerTime=created.toInstant(ZoneOffset.UTC).atZone(ZoneId.of("Asia/Ho_Chi_Minh")).format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        jdbc.update("INSERT INTO payment_attempts(order_id,txn_ref,amount_vnd,provider_create_time,expires_at) VALUES(?,?,?,?,?)",order,txn,total,providerTime,expires);
        jdbc.update("INSERT INTO payment_query_jobs(attempt_id,next_at,deadline,created_at,updated_at) SELECT id,?,?,?,? FROM payment_attempts WHERE txn_ref=?",created.plusMinutes(5),created.plusHours(24),created,created,txn);
        jdbc.update("UPDATE checkout_quotes SET consumed_order_id=? WHERE id=?",order,quote.id());
        jdbc.update("DELETE FROM cart_items WHERE cart_id=?",cart.id());
        jdbc.update("UPDATE carts SET version=version+1 WHERE id=?",cart.id());
        return new OrderView(orderPublic,total.toPlainString(),instant(expires),"PENDING","WAITING_PAYMENT");
    }

    @Transactional
    public OrderView view(AccountPrincipal account,String orderPublic){authorize(account,true);return viewLocked(account.id(),orderPublic);}
    private OrderView viewLocked(long owner,String publicId){
        var result=payments.readAndExpire(owner,publicId);
        return new OrderView(result.orderId(),result.amountVnd(),result.expiresAt(),result.paymentState(),result.fulfillmentState());
    }
    private List<Snapshot> snapshot(Publication pub,Cart cart){
        var items=jdbc.query("SELECT product_id,quantity FROM cart_items WHERE cart_id=? ORDER BY product_id FOR UPDATE",(r,n)->new Item(r.getLong(1),null,r.getLong(2)),cart.id());
        if(items.isEmpty())throw fail(409,"CART_EMPTY","Giỏ chưa có sản phẩm để xác nhận.");
        var lines=new ArrayList<Snapshot>();
        for(var item:items){
            var product=jdbc.queryForObject("SELECT product_id,immediate_disabled FROM products WHERE id=? FOR UPDATE",(r,n)->new Object[]{r.getString(1),r.getBoolean(2)},item.product());
            var mappings=jdbc.query("SELECT r.id,r.title,r.attributes,r.pricing_mode,gp.effective_price_vnd,gp.fx_snapshot_id,f.public_id,f.source_updated_at,f.state,gp.sellable,IF(c.archived_at IS NULL,c.state,NULL),gc.category_id FROM generation_products gp JOIN product_revisions r ON r.id=gp.revision_id JOIN categories c ON c.id=r.category_id LEFT JOIN generation_categories gc ON gc.generation_id=gp.generation_id AND gc.category_id=c.id LEFT JOIN fx_snapshots f ON f.id=gp.fx_snapshot_id WHERE gp.generation_id=? AND gp.product_id=? FOR SHARE",(r,n)->{
                String mode=r.getString(4);BigDecimal price=r.getBigDecimal(5);LocalDateTime until=null;
                if((boolean)product[1]||!r.getBoolean(10)||!"ACTIVE".equals(r.getString(11))||r.getObject(12)==null)throw fail(409,"PRODUCT_UNAVAILABLE","Sản phẩm trong giỏ chưa được phép mua.");
                if("USD_DERIVED".equals(mode)){
                    var source=r.getObject(8,LocalDateTime.class);until=source==null?null:source.plusHours(72);
                    if(source==null||!"VALIDATED".equals(r.getString(9))||now().isBefore(source)||now().isAfter(until))throw fail(409,"PRICE_UNAVAILABLE","Tỷ giá chưa hợp lệ; cần kiểm lại toàn bộ giỏ.");
                }
                if(price==null||price.signum()<=0)throw fail(409,"PRICE_UNAVAILABLE","Chưa có giá hợp lệ.");
                return new Snapshot(item.product(),r.getLong(1),(String)product[0],r.getString(2),r.getString(3),item.quantity(),price.toPlainString(),VndPricing.lineTotal(price,item.quantity()).toPlainString(),mode,(Long)r.getObject(6),r.getString(7),until);
            },pub.id(),item.product());
            if(mappings.isEmpty())throw fail(409,"PRODUCT_UNAVAILABLE","Sản phẩm chưa thuộc danh mục đang bán.");
            var inventory=jdbc.query("SELECT on_hand-reserved,stock_version FROM inventory WHERE product_id=? FOR UPDATE",(r,n)->new long[]{r.getLong(1),r.getLong(2)},item.product());
            if(inventory.isEmpty()||inventory.get(0)[0]<item.quantity()||inventory.get(0)[1]==Long.MAX_VALUE)throw fail(409,"STOCK_SHORTAGE","Không đủ hàng cho toàn bộ giỏ; chưa giữ hàng.");
            lines.add(mappings.get(0));
        }
        return List.copyOf(lines);
    }
    private Publication publication(){return jdbc.queryForObject("SELECT pc.state,pc.active_generation_id,g.public_id,g.state,g.manifest_hash,g.proof_json FROM publication_control pc LEFT JOIN catalog_generations g ON g.id=pc.active_generation_id WHERE pc.id=1 FOR SHARE",(r,n)->new Publication(r.getString(1),(Long)r.getObject(2),r.getString(3),"ACTIVE".equals(r.getString(4))&&r.getString(5)!=null&&r.getString(6)!=null));}
    private static void gate(Publication p){if(!"AVAILABLE".equals(p.state())||!p.proven())throw fail(503,"CATALOG_UNAVAILABLE","Danh mục đang chờ công bố; chưa thể xác nhận đơn.");}
    private Cart cart(AccountPrincipal account){var rows=jdbc.query("SELECT id,version FROM carts WHERE account_id=? AND state='ACTIVE' FOR UPDATE",(r,n)->new Cart(r.getLong(1),r.getLong(2)),account.id());if(rows.isEmpty())throw fail(409,"CART_EMPTY","Giỏ chưa có sản phẩm để xác nhận.");return rows.get(0);}
    private void authorize(AccountPrincipal account,boolean lock){
        if(account==null)throw fail(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
        var rows=jdbc.query("SELECT role,locked,email_verified_at IS NOT NULL,must_change_password,security_revision FROM accounts WHERE id=?"+(lock?" FOR UPDATE":""),(r,n)->new Object[]{r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getLong(5)},account.id());
        if(rows.isEmpty())throw session();var a=rows.get(0);
        if(!account.role().name().equals(a[0])||(boolean)a[1]||!(boolean)a[2]||account.mustChangePassword()!=(boolean)a[3]||account.securityRevision()!=(long)a[4])throw session();
        if((boolean)a[3])throw fail(403,"PASSWORD_CHANGE_REQUIRED","Vui lòng đổi mật khẩu trước khi xác nhận đơn.");
    }
    private String receipt(AccountPrincipal account,CheckoutInput input,boolean lock){
        var rows=jdbc.query("SELECT payload_hash,result_reference FROM client_operations WHERE owner_scope=? AND kind='CHECKOUT' AND operation_key=?"+(lock?" FOR UPDATE":""),(r,n)->new String[]{r.getString(1),r.getString(2)},scope(account),input.checkoutKey());
        if(rows.isEmpty())return null;if(!payload(input).equals(rows.get(0)[0]))throw fail(409,"CHECKOUT_CONFLICT","Mã xác nhận đã được dùng với nội dung khác.");return rows.get(0)[1];
    }
    private String payload(CheckoutInput input){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsString(input).getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable.");}}
    private void movement(long order,long reservation,long product,long delta,String kind,LocalDateTime at){jdbc.update("INSERT INTO stock_movements(product_id,kind,delta_on_hand,delta_reserved,event_key,occurred_at,order_id,reservation_id) VALUES(?,?,0,?,?,?,?,?)",product,kind,delta,kind+":"+order+":"+product,at,order,reservation);}
    private static void expected(Cart c,long v){if(c.version()!=v)throw fail(409,"CART_CHANGED","Giỏ đã thay đổi; vui lòng xem và xác nhận lại.");}
    private static String scope(AccountPrincipal a){return "MEMBER:"+a.id();}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS),ZoneOffset.UTC);}
    private static String instant(LocalDateTime t){return t==null?null:t.toInstant(ZoneOffset.UTC).toString();}
    private static CheckoutRequestException session(){return fail(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");}
    private static CheckoutRequestException changed(){return fail(409,"PRICE_CHANGED","Giỏ hoặc giá đã thay đổi; cần xem và xác nhận bản mới.");}
    private static CheckoutRequestException invalid(){return fail(422,"INVALID_CHECKOUT_INPUT","Phiên bản giỏ chưa hợp lệ.");}
    private static CheckoutRequestException fail(int status,String code,String message){return new CheckoutRequestException(status,code,message);}
}
