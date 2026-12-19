package thesis.webplatform.cart;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.payment.PaymentTransitions;
import thesis.webplatform.order.OrderInput;
import org.springframework.beans.factory.annotation.Autowired;

@Service
public class CartService {
    public record Line(String product_id,String title,String quantity,String item_version,CatalogReadService.Card card,String issue) {}
    public record View(String owner_type,String cart_version,String publication_state,String generation_id,List<Line> items,String total_vnd,boolean ready) {}
    public record Mutation(String cart_version,String product_id,String quantity,boolean changed) {}
    public record Merge(boolean consumed,boolean transferred) {}
    public record ReAddReceipt(String order_id,String cart_version,boolean changed) {}
    public record ReAdd(boolean accepted,String code,String message,ReAddReceipt receipt,View cart) {}
    private record Cart(long id,long version,String scope) {}
    private record Guest(long id,LocalDateTime expires,Long merged) {}
    private record Publication(String state,Long id,String publicId,boolean proven) {}
    private record Item(long product,String publicId,String title,long quantity,long version) {}
    private record Actor(String role,boolean locked,boolean verified,boolean forced,long revision) {}
    private final JdbcTemplate jdbc;
    private final CatalogReadService catalog;
    private final ObjectMapper json;
    private final Clock clock;
    private final PaymentTransitions payments;
    @Autowired
    public CartService(JdbcTemplate jdbc,CatalogReadService catalog,ObjectMapper json,Clock clock,PaymentTransitions payments){this.jdbc=jdbc;this.catalog=catalog;this.json=json;this.clock=clock;this.payments=payments;}
    public CartService(JdbcTemplate jdbc,CatalogReadService catalog,ObjectMapper json,Clock clock){this(jdbc,catalog,json,clock,new PaymentTransitions(jdbc,clock));}
    @Transactional
    public ReAdd reAdd(AccountPrincipal account,String orderId,String operationKey) {
        OrderInput.uuid(orderId);OrderInput.uuid(operationKey);
        if(account==null)throw session();
        var pub=publication();var owner=new CartOwner(account,null);var cart=owned(owner);
        String payload=hash(orderId);
        var old=jdbc.query("SELECT payload_hash,result_json FROM client_operations WHERE owner_scope=? AND kind='ORDER_READD' AND operation_key=?",
            (r,n)->new String[]{r.getString(1),r.getString(2)},cart.scope(),operationKey);
        if(!old.isEmpty()) {
            if(!payload.equals(old.get(0)[0]))return rejected("OPERATION_KEY_CONFLICT","Mã thao tác đã được dùng cho đơn khác.");
            return new ReAdd(true,null,null,json.readValue(old.get(0)[1],ReAddReceipt.class),viewLocked(owner,pub));
        }
        var order=payments.readAndExpire(account.id(),orderId);
        if(!Set.of("FAILED","CANCELLED","EXPIRED").contains(order.paymentState()))return rejected("ORDER_READD_NOT_ALLOWED","Chỉ thêm lại từ đơn thất bại, đã hủy hoặc hết hạn; đơn đã thanh toán không được coi là thất bại.");
        var rows=jdbc.query("SELECT product_id,quantity FROM order_items WHERE order_id=(SELECT id FROM orders WHERE public_id=? AND account_id=?) ORDER BY product_id",
            (r,n)->new long[]{r.getLong(1),r.getLong(2)},orderId,account.id());
        if(rows.isEmpty())throw new IllegalStateException("ORDER_ITEMS_INVARIANT");
        if(cart.version()==Long.MAX_VALUE)return rejected("CART_VERSION_LIMIT","Giỏ chưa thể cập nhật; vui lòng liên hệ quản trị.");
        var sums=new LinkedHashMap<Long,Long>();
        for(var row:rows) {
            var existing=jdbc.query("SELECT quantity,item_version FROM cart_items WHERE cart_id=? AND product_id=?",(r,n)->new long[]{r.getLong(1),r.getLong(2)},cart.id(),row[0]);
            if(!existing.isEmpty()&&existing.get(0)[1]==Long.MAX_VALUE)return rejected("CART_VERSION_LIMIT","Dòng hàng chưa thể cập nhật.");
            try{sums.put(row[0],plus(existing.isEmpty()?0:existing.get(0)[0],row[1]));}
            catch(CartRequestException error){return rejected(error.code(),error.getMessage());}
        }
        // Retain all lines as login merge does. The returned current view explains changed
        // price/stock/disabled/catalog conditions; re-add never copies old prices or holds stock.
        bump(cart);
        for(var entry:sums.entrySet())jdbc.update("INSERT INTO cart_items(cart_id,product_id,quantity) VALUES(?,?,?) ON DUPLICATE KEY UPDATE quantity=?,item_version=item_version+1",cart.id(),entry.getKey(),entry.getValue(),entry.getValue());
        var receipt=new ReAddReceipt(orderId,Long.toString(cart.version()+1),true);
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) VALUES(?,'ORDER_READD',?,?,?,?,'DONE',?)",cart.scope(),operationKey,payload,orderId,json.writeValueAsString(receipt),now());
        return new ReAdd(true,null,null,receipt,viewLocked(owner,pub));
    }
    private static ReAdd rejected(String code,String message){return new ReAdd(false,code,message,null,null);}
    @Transactional
    public View createGuest(String serverHash) {
        new CartOwner(null,serverHash);var now=now();
        jdbc.update("INSERT INTO guest_carts(token_hash,last_used_at,expires_at) VALUES(?,?,?)",serverHash,now,now.plusDays(7));
        return viewLocked(new CartOwner(null,serverHash),publication());
    }
    @Transactional
    public View view(CartOwner owner){return viewLocked(owner,publication());}
    private View viewLocked(CartOwner owner,Publication pub) {
        var cart=owned(owner);var items=items(cart.id());var lines=new ArrayList<Line>();BigDecimal total=BigDecimal.ZERO;
        boolean ready="AVAILABLE".equals(pub.state())&&pub.proven();
        for(var item:items){
            CatalogReadService.Card card=null;String issue=null;
            if(!pub.proven())issue="Danh mục chưa sẵn sàng; sản phẩm vẫn được giữ trong giỏ.";
            else {var snapshot=catalog.snapshotForTurn(pub.id(),pub.publicId(),item.publicId());card=snapshot.card();
                if(!"VALID".equals(snapshot.validationState()))issue="Sản phẩm chưa được phép mua hoặc chưa có giá hợp lệ.";
                else {
                    var available=jdbc.queryForList("SELECT on_hand-reserved FROM inventory WHERE product_id=?",Long.class,item.product());
                    if(available.isEmpty()||item.quantity()>available.get(0))issue="Số lượng vượt hàng hiện có; vui lòng sửa giỏ.";
                    if(!"AVAILABLE".equals(card.availability()))issue="Sản phẩm hiện chưa đủ điều kiện mua.";
                }
            }
            if(issue!=null||card==null||card.effective_price_vnd()==null){ready=false;total=null;}
            else if(total!=null)total=total.add(new BigDecimal(card.effective_price_vnd()).multiply(BigDecimal.valueOf(item.quantity())));
            lines.add(new Line(item.publicId(),card==null?item.title():card.title(),Long.toString(item.quantity()),Long.toString(item.version()),card,issue));
        }
        if(total!=null&&total.compareTo(new BigDecimal("99999999999999999999"))>0){total=null;ready=false;}
        return new View(owner.account()==null?"GUEST":"MEMBER",Long.toString(cart.version()),pub.state(),pub.publicId(),List.copyOf(lines),total==null?null:total.toPlainString(),ready&&!lines.isEmpty());
    }
    @Transactional
    public Mutation add(CartOwner owner,CartInput.Add input) {
        var pub=publication();var cart=owned(owner);
        String hash=hash(input.productId()+"\n"+input.quantity());
        var old=jdbc.query("SELECT payload_hash,result_json FROM client_operations WHERE owner_scope=? AND kind='CART_ADD' AND operation_key=?",
                (r,n)->new String[]{r.getString(1),r.getString(2)},cart.scope(),input.operationKey());
        if(!old.isEmpty()){
            if(!hash.equals(old.get(0)[0]))throw conflict("OPERATION_KEY_CONFLICT","Mã thao tác đã được dùng với nội dung khác.");
            return json.readValue(old.get(0)[1],Mutation.class);
        }
        long product=product(input.productId());
        var quantities=jdbc.queryForList("SELECT quantity FROM cart_items WHERE cart_id=? AND product_id=?",Long.class,cart.id(),product);
        long quantity=plus(quantities.isEmpty()?0:quantities.get(0),input.quantity());validate(pub,product,input.productId(),quantity);
        bump(cart);
        jdbc.update("INSERT INTO cart_items(cart_id,product_id,quantity) VALUES(?,?,?) ON DUPLICATE KEY UPDATE quantity=?,item_version=item_version+1",cart.id(),product,quantity,quantity);
        var result=new Mutation(Long.toString(cart.version()+1),input.productId(),Long.toString(quantity),true);
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) VALUES(?,'CART_ADD',?,?,?,?,'DONE',?)",cart.scope(),input.operationKey(),hash,Long.toString(cart.id()),json.writeValueAsString(result),now());
        return result;
    }
    @Transactional
    public Mutation set(CartOwner owner,String productId,CartInput.SetQuantity input) {
        CartInput.product(productId);var pub=publication();var cart=owned(owner);expected(cart,input.expectedVersion());
        var item=find(cart,productId);validate(pub,item.product(),productId,input.quantity());
        if(item.quantity()==input.quantity())return new Mutation(Long.toString(cart.version()),productId,Long.toString(item.quantity()),false);
        bump(cart);jdbc.update("UPDATE cart_items SET quantity=?,item_version=item_version+1 WHERE cart_id=? AND product_id=?",input.quantity(),cart.id(),item.product());
        return new Mutation(Long.toString(cart.version()+1),productId,Long.toString(input.quantity()),true);
    }
    @Transactional
    public Mutation remove(CartOwner owner,String productId,long expectedVersion) {
        CartInput.product(productId);if(expectedVersion<0)throw CartInput.invalid();
        publication();var cart=owned(owner);expected(cart,expectedVersion);var item=find(cart,productId);
        bump(cart);jdbc.update("DELETE FROM cart_items WHERE cart_id=? AND product_id=?",cart.id(),item.product());
        return new Mutation(Long.toString(cart.version()+1),productId,"0",true);
    }
    @Transactional
    public Merge merge(AccountPrincipal account,String guestHash) {
        if(account==null)throw new IllegalArgumentException("Authenticated merge required.");
        authorize(account);if(guestHash==null)return new Merge(false,false);
        new CartOwner(null,guestHash);var guest=guest(guestHash);
        if(guest==null)return new Merge(false,false);
        if(guest.merged()!=null)return new Merge(true,false);
        if(!now().isBefore(guest.expires()))return new Merge(false,false);
        long memberId=ensureCart(account.id(),null),sourceId=ensureCart(null,guest.id());
        var locked=jdbc.query("SELECT id,version FROM carts WHERE id IN (?,?) ORDER BY id FOR UPDATE",(r,n)->new long[]{r.getLong(1),r.getLong(2)},memberId,sourceId);
        long memberVersion=locked.stream().filter(r->r[0]==memberId).findFirst().orElseThrow()[1];
        var target=new Cart(memberId,memberVersion,"MEMBER:"+account.id());
        var source=items(sourceId);
        String sourceScope="GUEST:"+guest.id();
        long receiptConflicts=jdbc.queryForObject("SELECT COUNT(*) FROM client_operations s JOIN client_operations t ON t.owner_scope=? AND t.kind=s.kind AND t.operation_key=s.operation_key WHERE s.owner_scope=? AND s.kind='CART_ADD' AND s.payload_hash<>t.payload_hash",Long.class,target.scope(),sourceScope);
        if(receiptConflicts>0)throw conflict("OPERATION_KEY_CONFLICT","Chưa gộp được giỏ vì mã thao tác trùng nội dung khác; cả hai giỏ được giữ.");
        if(!source.isEmpty()) {
            // Validate every sum before changing either cart. No stock cap or line discard.
            var sums=new LinkedHashMap<Long,Long>();
            for(var item:source){var values=jdbc.queryForList("SELECT quantity FROM cart_items WHERE cart_id=? AND product_id=?",Long.class,memberId,item.product());sums.put(item.product(),plus(values.isEmpty()?0:values.get(0),item.quantity()));}
            bump(target);
            for(var entry:sums.entrySet())jdbc.update("INSERT INTO cart_items(cart_id,product_id,quantity) VALUES(?,?,?) ON DUPLICATE KEY UPDATE quantity=?,item_version=item_version+1",memberId,entry.getKey(),entry.getValue(),entry.getValue());
        }
        // Preserve guest receipts and copy aliases to the member namespace. A late response
        // retry from another still-open tab must not add again after login merged its line.
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) SELECT ?,s.kind,s.operation_key,s.payload_hash,?,s.result_json,s.state,s.created_at FROM client_operations s WHERE s.owner_scope=? AND s.kind='CART_ADD' AND NOT EXISTS(SELECT 1 FROM client_operations t WHERE t.owner_scope=? AND t.kind=s.kind AND t.operation_key=s.operation_key)",target.scope(),Long.toString(memberId),sourceScope,target.scope());
        jdbc.update("UPDATE carts SET state='MERGED' WHERE id=?",sourceId);
        jdbc.update("UPDATE guest_carts SET consumed_at=?,merged_account_id=? WHERE id=?",now(),account.id(),guest.id());
        return new Merge(true,!source.isEmpty());
    }
    private Publication publication() {
        var rows=jdbc.query("SELECT pc.state,pc.active_generation_id,g.public_id,g.state,g.manifest_hash,g.proof_json FROM publication_control pc LEFT JOIN catalog_generations g ON g.id=pc.active_generation_id WHERE pc.id=1 FOR SHARE",
                (r,n)->new Publication(r.getString(1),(Long)r.getObject(2),r.getString(3),"ACTIVE".equals(r.getString(4))&&r.getString(5)!=null&&r.getString(6)!=null));
        if(rows.size()!=1)throw unavailable();return rows.get(0);
    }
    private Cart owned(CartOwner owner) {
        if(owner==null)throw expired();
        if(owner.account()!=null){authorize(owner.account());long id=ensureCart(owner.account().id(),null);return cart(id,"MEMBER:"+owner.account().id());}
        var guest=guest(owner.guestHash());
        if(guest==null||guest.merged()!=null||!now().isBefore(guest.expires()))throw expired();
        var now=now();jdbc.update("UPDATE guest_carts SET last_used_at=?,expires_at=? WHERE id=?",now,now.plusDays(7),guest.id());
        return cart(ensureCart(null,guest.id()),"GUEST:"+guest.id());
    }
    private void authorize(AccountPrincipal account) {
        var rows=jdbc.query("SELECT role,locked,email_verified_at IS NOT NULL,must_change_password,security_revision FROM accounts WHERE id=? FOR UPDATE",
                (r,n)->new Actor(r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getLong(5)),account.id());
        if(rows.isEmpty())throw session();var a=rows.get(0);
        if(!a.role().equals(account.role().name())||a.locked()||!a.verified()||a.revision()!=account.securityRevision()||a.forced()!=account.mustChangePassword())throw session();
        if(a.forced())throw new CartRequestException(403,"PASSWORD_CHANGE_REQUIRED","Vui lòng đổi mật khẩu trước khi sử dụng giỏ thành viên.");
    }
    private Guest guest(String hash){var rows=jdbc.query("SELECT id,expires_at,merged_account_id FROM guest_carts WHERE token_hash=? FOR UPDATE",(r,n)->new Guest(r.getLong(1),r.getObject(2,LocalDateTime.class),(Long)r.getObject(3)),hash);return rows.isEmpty()?null:rows.get(0);}
    private long ensureCart(Long account,Long guest){
        jdbc.update("INSERT INTO carts(account_id,guest_cart_id,state) VALUES(?,?,'ACTIVE') ON DUPLICATE KEY UPDATE id=id",account,guest);
        return jdbc.queryForObject("SELECT id FROM carts WHERE active_owner_key=?",Long.class,account!=null?"MEMBER:"+account:"GUEST:"+guest);
    }
    private Cart cart(long id,String scope){return jdbc.queryForObject("SELECT id,version FROM carts WHERE id=? AND state='ACTIVE' FOR UPDATE",(r,n)->new Cart(r.getLong(1),r.getLong(2),scope),id);}
    private List<Item> items(long id){return jdbc.query("SELECT p.id,p.product_id,r.title,ci.quantity,ci.item_version FROM cart_items ci JOIN products p ON p.id=ci.product_id LEFT JOIN product_revisions r ON r.id=p.desired_revision_id WHERE ci.cart_id=? ORDER BY p.id",(r,n)->new Item(r.getLong(1),r.getString(2),r.getString(3),r.getLong(4),r.getLong(5)),id);}
    private Item find(Cart cart,String publicId){return items(cart.id()).stream().filter(i->i.publicId().equals(publicId)).findFirst().orElseThrow(()->new CartRequestException(404,"CART_ITEM_NOT_FOUND","Không tìm thấy sản phẩm trong giỏ của bạn."));}
    private long product(String publicId){var ids=jdbc.queryForList("SELECT id FROM products WHERE product_id=?",Long.class,publicId);if(ids.isEmpty())throw new CartRequestException(404,"PRODUCT_NOT_FOUND","Không tìm thấy sản phẩm đang được phép mua.");return ids.get(0);}
    private void validate(Publication pub,long id,String publicId,long quantity){
        if(!"AVAILABLE".equals(pub.state())||!pub.proven())throw unavailable();
        var snapshot=catalog.snapshotForTurn(pub.id(),pub.publicId(),publicId);
        if(!"VALID".equals(snapshot.validationState())||!"AVAILABLE".equals(snapshot.card().availability()))throw conflict("PRODUCT_UNAVAILABLE","Sản phẩm hiện chưa được phép mua hoặc chưa có giá hợp lệ.");
        var available=jdbc.queryForList("SELECT on_hand-reserved FROM inventory WHERE product_id=? FOR SHARE",Long.class,id);
        if(available.isEmpty()||quantity>available.get(0))throw conflict("INSUFFICIENT_STOCK","Số lượng vượt hàng hiện có; giỏ chưa được thay đổi.");
    }
    private void bump(Cart cart){if(cart.version()==Long.MAX_VALUE)throw conflict("CART_VERSION_LIMIT","Giỏ chưa thể cập nhật; vui lòng liên hệ quản trị.");jdbc.update("UPDATE carts SET version=version+1 WHERE id=?",cart.id());}
    private static void expected(Cart cart,long version){if(cart.version()!=version)throw conflict("CART_VERSION_CONFLICT","Giỏ đã thay đổi; vui lòng tải lại trước khi sửa.");}
    private static long plus(long a,long b){try{return Math.addExact(a,b);}catch(ArithmeticException e){throw conflict("QUANTITY_OVERFLOW","Tổng số lượng vượt giới hạn; dữ liệu giỏ chưa thay đổi.");}}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS),ZoneOffset.UTC);}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable.");}}
    private static CartRequestException conflict(String code,String message){return new CartRequestException(409,code,message);}
    static CartRequestException expired(){return conflict("GUEST_CART_EXPIRED","Giỏ khách đã hết hiệu lực; vui lòng tải lại giỏ.");}
    private static CartRequestException session(){return new CartRequestException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");}
    private static CartRequestException unavailable(){return new CartRequestException(503,"CATALOG_UNAVAILABLE","Danh mục đang chờ công bố; chưa thể thêm hoặc sửa số lượng mua.");}
}
