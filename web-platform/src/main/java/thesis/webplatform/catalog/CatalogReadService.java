package thesis.webplatform.catalog;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class CatalogReadService {
    public record Filter(String keyword,String categoryId,BigDecimal minPrice,BigDecimal maxPrice,int page,int size) {
        public Filter {
            keyword=keyword==null ? "" : keyword.strip();
            categoryId=categoryId==null || categoryId.isBlank() ? null : categoryId;
            if (keyword.codePointCount(0,keyword.length())>200 || keyword.indexOf('\0')>=0
                    || (categoryId!=null && !categoryId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                    || page<0 || size<1 || size>100 || !validMoney(minPrice) || !validMoney(maxPrice)
                    || (minPrice!=null && maxPrice!=null && minPrice.compareTo(maxPrice)>0)) throw new CatalogRequestException(422,"INVALID_FILTER","Bộ lọc không hợp lệ. Giá phải là số nguyên VND, trang từ 0 và mỗi trang từ 1–100 sản phẩm.");
        }
        private static boolean validMoney(BigDecimal n) { return n==null || (n.signum()>=0 && n.stripTrailingZeros().scale()<=0 && n.compareTo(new BigDecimal("99999999999999999999"))<=0); }
    }
    public record Category(String category_id,String name,String normalized_path) {
        @JsonProperty(value="category_display_path", access=JsonProperty.Access.READ_ONLY)
        public String displayPath() { return CategoryLabels.displayPath(normalized_path); }
    }
    public record Card(String product_id,String title,String category_id,String category_path,String description,
                       Map<String,String> attributes,String image_url,List<String> images,String effective_price_vnd,
                       String pricing_mode,String fx_snapshot_id,String generation_id,String availability,String warning) {
        @JsonProperty(value="category_display_path", access=JsonProperty.Access.READ_ONLY)
        public String categoryDisplayPath() { return CategoryLabels.displayPath(category_path); }
    }
    public record Page(String publication_state,String generation_id,int page,int size,long total,
                       List<Card> items,List<Category> categories) {}
    public record TurnSnapshot(Long productId,String validationState,Card card) {}
    private record TurnProduct(long id,boolean disabled) {}
    private record TurnMapping(Card card,String categoryState,Long mappedCategory) {}
    private record Published(String state,Long id,String publicId) {}
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    public CatalogReadService(JdbcTemplate jdbc,ObjectMapper json,Clock clock) { this.jdbc=jdbc; this.json=json; this.clock=clock; }
    @Transactional(readOnly=true)
    public Page list(Filter filter) {
        var published=published();
        if (published.id()==null) return new Page(published.state(),null,filter.page(),filter.size(),0,List.of(),List.of());
        var args=new ArrayList<Object>(); args.add(published.id());
        String where=" WHERE gp.generation_id=? AND p.immediate_disabled=FALSE AND c.state='ACTIVE' AND c.archived_at IS NULL";
        if (!filter.keyword().isEmpty()) {
            where+=" AND r.title LIKE ? ESCAPE '='";
            args.add("%"+filter.keyword().replace("=","==").replace("%","=%").replace("_","=_")+"%");
        }
        if (filter.categoryId()!=null) { where+=" AND c.public_id=?"; args.add(filter.categoryId()); }
        if (filter.minPrice()!=null) { where+=" AND gp.effective_price_vnd>=?"; args.add(filter.minPrice()); }
        if (filter.maxPrice()!=null) { where+=" AND gp.effective_price_vnd<=?"; args.add(filter.maxPrice()); }
        String joins=" FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id JOIN categories c ON c.id=r.category_id";
        long total=jdbc.queryForObject("SELECT COUNT(*)"+joins+where,Long.class,args.toArray());
        var pageArgs=new ArrayList<>(args); pageArgs.add(filter.size()); pageArgs.add((long)filter.page()*filter.size());
        List<Card> cards=jdbc.query(selection()+joins+auxiliaryJoins()+where+" ORDER BY p.id LIMIT ? OFFSET ?",
                (rs,row)->card(rs,published.publicId()),pageArgs.toArray());
        List<Category> categories=jdbc.query("SELECT DISTINCT c.public_id,c.name,c.normalized_path"+joins+" WHERE gp.generation_id=? AND p.immediate_disabled=FALSE AND c.state='ACTIVE' AND c.archived_at IS NULL ORDER BY c.normalized_path,c.public_id",
                (rs,row)->new Category(rs.getString(1),rs.getString(2),rs.getString(3)),published.id());
        return new Page(published.state(),published.publicId(),filter.page(),filter.size(),total,cards,categories);
    }
    @Transactional(readOnly=true)
    public Card detail(String productId) {
        if (!productId.matches("[A-Za-z0-9_-]{1,64}")) throw missing();
        var published=published();
        if (published.id()==null) throw missing();
        var cards=jdbc.query(selection()+" FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id JOIN categories c ON c.id=r.category_id"+auxiliaryJoins()
                        +" WHERE gp.generation_id=? AND p.product_id=? AND p.immediate_disabled=FALSE AND c.state='ACTIVE' AND c.archived_at IS NULL",
                (rs,row)->card(rs,published.publicId()),published.id(),productId);
        if (cards.isEmpty()) throw missing();
        return cards.get(0);
    }
    /** Internal result lookup against the claimed generation, never the current browser pointer. */
    @Transactional
    public TurnSnapshot snapshotForTurn(long generationId,String generationPublicId,String productId) {
        if(productId==null||!productId.matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalArgumentException("Invalid validated recommendation ID.");
        var products=jdbc.query("SELECT id,immediate_disabled FROM products WHERE product_id=? FOR SHARE",(r,n)->new TurnProduct(r.getLong(1),r.getBoolean(2)),productId);
        if(products.isEmpty())return new TurnSnapshot(null,"UNKNOWN_ID",null);
        long id=products.get(0).id();
        var mappings=jdbc.query(selection()+",IF(c.archived_at IS NULL,c.state,NULL) AS category_state,gc.category_id AS mapped_category FROM generation_products gp JOIN catalog_generations g ON g.id=gp.generation_id JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id JOIN categories c ON c.id=r.category_id LEFT JOIN generation_categories gc ON gc.generation_id=gp.generation_id AND gc.category_id=c.id"+auxiliaryJoins()
                        +" WHERE gp.generation_id=? AND g.public_id=? AND p.id=?",
                (rs,row)->new TurnMapping(card(rs,generationPublicId),rs.getString("category_state"),(Long)rs.getObject("mapped_category")),generationId,generationPublicId,id);
        if(mappings.isEmpty()||mappings.get(0).mappedCategory()==null)return new TurnSnapshot(id,"NOT_IN_GENERATION",null);
        if(products.get(0).disabled())return new TurnSnapshot(id,"DISABLED",null);
        if(!"ACTIVE".equals(mappings.get(0).categoryState()))return new TurnSnapshot(id,"CATEGORY_INACTIVE",null);
        var card=mappings.get(0).card();
        if(Set.of("PRICE_UNAVAILABLE","UNAVAILABLE").contains(card.availability()))return new TurnSnapshot(id,"PRICE_UNAVAILABLE",null);
        return new TurnSnapshot(id,"VALID",card);
    }
    private Published published() {
        var rows=jdbc.query("SELECT pc.state,pc.active_generation_id,g.public_id,g.state,g.manifest_hash,g.proof_json FROM publication_control pc LEFT JOIN catalog_generations g ON g.id=pc.active_generation_id WHERE pc.id=1",
                (rs,row)->{
                    Long id=(Long)rs.getObject("active_generation_id"); String state=rs.getString(1);
                    if (id==null && "BOOTSTRAP".equals(state)) return new Published(state,null,null);
                    if (id==null || !"ACTIVE".equals(rs.getString(4)) || rs.getString(5)==null || rs.getString(6)==null) {
                        throw new CatalogRequestException(503,"CATALOG_UNAVAILABLE","Chưa thể tải danh mục sản phẩm. Vui lòng thử lại sau.");
                    }
                    return new Published(state,id,rs.getString(3));
                });
        if (rows.size()!=1) throw new CatalogRequestException(503,"CATALOG_UNAVAILABLE","Chưa thể tải danh mục sản phẩm. Vui lòng thử lại sau.");
        return rows.get(0);
    }
    private static String selection() {
        return "SELECT p.product_id,r.id AS revision_id,r.title,r.description,r.attributes,r.pricing_mode,c.public_id AS category_public_id,c.normalized_path,gp.effective_price_vnd,gp.sellable,f.public_id AS fx_public_id,f.state AS fx_state,f.source_updated_at,(i.on_hand-i.reserved) AS stock_available";
    }
    private static String auxiliaryJoins() { return " LEFT JOIN fx_snapshots f ON f.id=gp.fx_snapshot_id LEFT JOIN inventory i ON i.product_id=p.id"; }
    private Card card(java.sql.ResultSet rs,String generation) throws java.sql.SQLException {
        var raw=json.readTree(rs.getString("attributes")); var attributes=new LinkedHashMap<String,String>();
        for (String key:List.of("brand","color","color_raw","material","product_dimensions_raw","size_raw","style","features")) {
            var node=raw.get(key); attributes.put(key,node==null || node.isNull() ? null : node.asString());
        }
        List<String> images=jdbc.query("SELECT pm.external_https_url,ma.public_id,ma.state FROM product_media pm LEFT JOIN media_assets ma ON ma.id=pm.asset_id WHERE pm.revision_id=? ORDER BY pm.position",
                (media,row)->{
                    String url=media.getString(1);
                    if (url!=null) return CatalogSourceReader.safeHttps(url) ? url : null;
                    // The delivery endpoint independently checks the active reference and file integrity.
                    return "AVAILABLE".equals(media.getString(3)) ? "/media/"+media.getString(2) : null;
                },rs.getLong("revision_id")).stream().filter(Objects::nonNull).toList();
        String mode=rs.getString("pricing_mode"),fx=rs.getString("fx_public_id"),warning=null;
        BigDecimal price=rs.getBigDecimal("effective_price_vnd");
        boolean validPrice=price!=null && price.signum()>0;
        if ("USD_DERIVED".equals(mode)) {
            // DATETIME stores our UTC wall value; Timestamp.toLocalDateTime would reinterpret it in the JVM zone.
            var sourceTime=rs.getObject("source_updated_at",LocalDateTime.class);
            if (sourceTime==null || !"VALIDATED".equals(rs.getString("fx_state"))) {
                validPrice=false; price=null; warning="Chưa có giá quy đổi hợp lệ.";
            } else {
                Instant updated=sourceTime.toInstant(ZoneOffset.UTC);
                Duration age=Duration.between(updated,clock.instant());
                if (age.isNegative()) {
                    validPrice=false; price=null; warning="Chưa có giá quy đổi hợp lệ.";
                } else if (age.compareTo(Duration.ofHours(72))>0) {
                    validPrice=false; warning="Tỷ giá đã hết hạn; chưa thể mua sản phẩm này.";
                }
            }
        }
        boolean inStock=rs.getObject("stock_available")!=null && rs.getLong("stock_available")>0;
        String availability=!validPrice ? "PRICE_UNAVAILABLE" : !rs.getBoolean("sellable") ? "UNAVAILABLE" : !inStock ? "OUT_OF_STOCK" : "AVAILABLE";
        return new Card(rs.getString("product_id"),rs.getString("title"),rs.getString("category_public_id"),
                rs.getString("normalized_path"),rs.getString("description"),Collections.unmodifiableMap(attributes),
                images.isEmpty() ? null : images.get(0),images,price==null ? null : price.toPlainString(),mode,fx,generation,availability,warning);
    }
    private static CatalogRequestException missing() { return new CatalogRequestException(404,"PRODUCT_NOT_FOUND","Không tìm thấy sản phẩm đang được công bố."); }
}
