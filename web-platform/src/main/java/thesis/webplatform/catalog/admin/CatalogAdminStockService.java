package thesis.webplatform.catalog.admin;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.CatalogRequestException;

@Service
public class CatalogAdminStockService {
    public record Input(long onHand,long expectedVersion,String reason){
        public Input {
            reason=reason==null?"":reason.strip();
            if(onHand<0||expectedVersion<0||reason.isEmpty()||reason.codePointCount(0,reason.length())>200||reason.codePoints().anyMatch(Character::isISOControl))throw CatalogAdminReadService.invalid();
        }
    }
    public record Stock(String product_id,String on_hand,String reserved,String available,String stock_version){}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    public CatalogAdminStockService(JdbcTemplate jdbc,ObjectMapper json,Clock clock){this.jdbc=jdbc;this.json=json;this.clock=clock;}
    @Transactional
    public Stock adjust(AccountPrincipal principal,String productId,Input input,String requestId){
        if(productId==null||!productId.matches("[A-Za-z0-9_-]{1,64}")||requestId==null||!UUID.fromString(requestId).toString().equals(requestId))throw CatalogAdminReadService.invalid();
        // Current locking reads avoid both a repeatable-read snapshot and a cached JPA Account.
        jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);
        CatalogAdminAuthorization.require(jdbc,principal);
        var products=jdbc.queryForList("SELECT id FROM products WHERE product_id=? AND archived_at IS NULL FOR UPDATE",productId);if(products.isEmpty())throw error(404,"PRODUCT_NOT_FOUND","Không tìm thấy sản phẩm.");long id=((Number)products.get(0).get("id")).longValue();
        var rows=jdbc.queryForList("SELECT on_hand,reserved,stock_version FROM inventory WHERE product_id=? FOR UPDATE",id);if(rows.isEmpty())throw error(503,"INVENTORY_UNAVAILABLE","Chưa có dữ liệu tồn kho cho sản phẩm.");
        var stock=rows.get(0);long old=((Number)stock.get("on_hand")).longValue(),reserved=((Number)stock.get("reserved")).longValue(),version=((Number)stock.get("stock_version")).longValue();
        if(version!=input.expectedVersion())throw error(409,"STOCK_VERSION_CONFLICT","Tồn kho đã thay đổi. Vui lòng tải lại trước khi chỉnh.");
        if(input.onHand()<reserved)throw error(409,"STOCK_BELOW_RESERVED","Tồn tổng không được thấp hơn số lượng đang giữ cho đơn hàng.");
        if(old==input.onHand())return view(productId,old,reserved,version);
        if(version==Long.MAX_VALUE)throw error(409,"STOCK_VERSION_LIMIT","Phiên bản tồn kho đã đạt giới hạn; cần kiểm tra trước khi chỉnh.");
        LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        jdbc.update("UPDATE inventory SET on_hand=?,stock_version=stock_version+1 WHERE product_id=?",input.onHand(),id);
        jdbc.update("INSERT INTO stock_movements(product_id,actor_id,kind,delta_on_hand,delta_reserved,event_key,occurred_at,reason) VALUES(?,?,'ADMIN_ADJUST',?,0,?,?,?)",id,principal.id(),input.onHand()-old,requestId,now,input.reason());
        jdbc.update("INSERT INTO catalog_admin_audit(actor_id,target_product_id,action,before_safe,after_safe,occurred_at,request_id) VALUES(?,?,'STOCK',?,?,?,?)",principal.id(),id,safe(old,reserved,version),safe(input.onHand(),reserved,version+1),now,requestId);
        return view(productId,input.onHand(),reserved,version+1);
    }
    private String safe(long onHand,long reserved,long version){return json.writeValueAsString(Map.of("on_hand",onHand,"reserved",reserved,"stock_version",version));}
    private static Stock view(String product,long onHand,long reserved,long version){return new Stock(product,Long.toString(onHand),Long.toString(reserved),Long.toString(onHand-reserved),Long.toString(version));}
    private static CatalogRequestException error(int status,String code,String message){return new CatalogRequestException(status,code,message);}
}
