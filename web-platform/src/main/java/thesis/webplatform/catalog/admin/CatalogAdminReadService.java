package thesis.webplatform.catalog.admin;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.CatalogRequestException;
import thesis.webplatform.catalog.CatalogSourceReader;
import thesis.webplatform.catalog.CategoryLabels;

@Service
public class CatalogAdminReadService {
    public record Filter(String keyword,String source,Boolean disabled,String categoryId,int page,int size,boolean archived) {
        public Filter(String keyword,String source,Boolean disabled,String categoryId,int page,int size) {
            this(keyword,source,disabled,categoryId,page,size,false);
        }
        public Filter {
            keyword=keyword==null?"":keyword.strip();
            if(keyword.codePointCount(0,keyword.length())>200||keyword.indexOf('\0')>=0||source!=null&&!Set.of("DATASET1","ADMIN").contains(source)
                    ||categoryId!=null&&!uuid(categoryId)||page<0||size<1||size>100)throw invalid();
        }
    }
    public record Product(String product_id,String source,String title,String category_id,String category_path,String pricing_mode,
                          String source_price_usd,String fixed_price_vnd,String revision,boolean disabled,String on_hand,
                          String reserved,String available,String stock_version,String published_revision,
                          boolean archived,boolean ever_published) {
        public Product(String id,String source,String title,String categoryId,String path,String pricing,String usd,String fixed,
                       String revision,boolean disabled,String onHand,String reserved,String available,String stockVersion,String published) {
            this(id,source,title,categoryId,path,pricing,usd,fixed,revision,disabled,onHand,reserved,available,stockVersion,published,false,published!=null);
        }
        public String displayCategoryPath() { return CategoryLabels.adminPath(category_path); }
    }
    public record Page(List<Product> items,long total,int page,int size,String publication_state) {}
    public record Media(String asset_id,String external_https_url,int position,String state) {}
    public record Detail(Product product,String description,JsonNode attributes,List<Media> media) {}
    public record Category(String category_id,String name,String normalized_path,String parent_id,String state,boolean archived) {
        public Category(String id,String name,String path,String parent,String state) {
            this(id,name,path,parent,state,false);
        }
        public String displayPath() { return CategoryLabels.adminPath(normalized_path); }
    }
    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final ObjectMapper json;
    public CatalogAdminReadService(JdbcTemplate jdbc,AccountRepository accounts,ObjectMapper json){this.jdbc=jdbc;this.accounts=accounts;this.json=json;}
    public static CatalogRequestException invalid(){return new CatalogRequestException(422,"INVALID_CATALOG_INPUT","Thông tin sản phẩm, tồn kho hoặc bộ lọc không hợp lệ.");}
    private static boolean uuid(String value){try{return UUID.fromString(value).toString().equals(value);}catch(IllegalArgumentException e){return false;}}
    @Transactional(readOnly=true) public void authorizeUi(AccountPrincipal principal){authorize(principal);}
    private void authorize(AccountPrincipal principal){
        if(principal==null)throw new CatalogRequestException(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
        var account=accounts.findById(principal.id()).orElseThrow(()->new CatalogRequestException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực."));
        if(!principal.isCurrent(account))throw new CatalogRequestException(401,"SESSION_EXPIRED","Phiên đăng nhập đã hết hiệu lực.");
        if(account.getRole()!=Account.Role.ADMIN||account.isMustChangePassword())throw new CatalogRequestException(403,"ACCESS_DENIED","Bạn không có quyền thực hiện thao tác này.");
    }
    private static final String JOINS=" FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id AND r.product_id=p.id JOIN categories c ON c.id=r.category_id LEFT JOIN inventory i ON i.product_id=p.id LEFT JOIN publication_control pc ON pc.id=1 LEFT JOIN generation_products gp ON gp.generation_id=pc.active_generation_id AND gp.product_id=p.id LEFT JOIN product_revisions published ON published.id=gp.revision_id";
    private static final String SELECT="SELECT p.product_id,p.source,r.title,c.public_id category_id,c.normalized_path,r.pricing_mode,r.source_price_usd,r.fixed_price_vnd,r.revision_no,p.immediate_disabled,i.on_hand,i.reserved,(i.on_hand-i.reserved) available,i.stock_version,published.revision_no published_revision,"
            + "p.archived_at IS NOT NULL,EXISTS (SELECT 1 FROM generation_products history JOIN catalog_generations g ON g.id=history.generation_id WHERE history.product_id=p.id AND g.activated_at IS NOT NULL)";
    private Product product(java.sql.ResultSet r,int row) throws java.sql.SQLException {
        return new Product(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getBoolean(10),r.getString(11),r.getString(12),r.getString(13),r.getString(14),r.getString(15),r.getBoolean(16),r.getBoolean(17));
    }
    @Transactional(readOnly=true)
    public Page list(AccountPrincipal principal,Filter filter){
        authorize(principal);var args=new ArrayList<Object>();
        String keyword="%"+filter.keyword().replace("!","!!").replace("%","!%").replace("_","!_")+"%";
        // IDs are ASCII with case-sensitive identity. Unicode input cannot match an ID,
        // and comparing it to ascii_bin in LIKE causes MySQL collation error 1270.
        boolean searchId=filter.keyword().codePoints().allMatch(c->c<=127);
        String where=searchId?" WHERE (r.title LIKE ? ESCAPE '!' OR p.product_id LIKE ? ESCAPE '!')":" WHERE r.title LIKE ? ESCAPE '!'";
        args.add(keyword);if(searchId)args.add(keyword);
        where+=filter.archived()?" AND p.archived_at IS NOT NULL":" AND p.archived_at IS NULL";
        if(filter.source()!=null){where+=" AND p.source=?";args.add(filter.source());}
        if(filter.disabled()!=null){where+=" AND p.immediate_disabled=?";args.add(filter.disabled());}
        if(filter.categoryId()!=null){where+=" AND c.public_id=?";args.add(filter.categoryId());}
        long total=jdbc.queryForObject("SELECT COUNT(*)"+JOINS+where,Long.class,args.toArray());args.add(filter.size());args.add((long)filter.page()*filter.size());
        var items=jdbc.query(SELECT+JOINS+where+" ORDER BY p.id LIMIT ? OFFSET ?",this::product,args.toArray());
        String state=jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class);
        return new Page(items,total,filter.page(),filter.size(),state);
    }
    @Transactional(readOnly=true)
    public Map<String,String> previewImages(AccountPrincipal principal,List<Product> items,boolean localMediaEnabled){
        authorize(principal);if(items.size()>100)throw invalid();if(items.isEmpty())return Map.of();
        var images=new LinkedHashMap<String,String>();
        var ids=items.stream().map(Product::product_id).toArray();
        String placeholders=String.join(",",Collections.nCopies(ids.length,"?"));
        // HTML only: resolve the desired revision, never substitute a public URL for a private upload.
        jdbc.query("SELECT p.product_id,ma.public_id,ma.state,pm.external_https_url FROM products p JOIN product_media pm ON pm.revision_id=p.desired_revision_id LEFT JOIN media_assets ma ON ma.id=pm.asset_id WHERE p.product_id IN ("+placeholders+") ORDER BY p.id,pm.position",(org.springframework.jdbc.core.RowCallbackHandler)r->{
            String id=r.getString(1),asset=r.getString(2),state=r.getString(3),external=r.getString(4);
            if(images.containsKey(id))return;
            if(localMediaEnabled&&asset!=null&&Set.of("STAGED","AVAILABLE").contains(state))images.put(id,"/api/admin/media/"+asset);
            else if(external!=null&&CatalogSourceReader.safeHttps(external))images.put(id,external);
        },ids);
        return Map.copyOf(images);
    }
    @Transactional(readOnly=true)
    public Detail detail(AccountPrincipal principal,String productId){
        authorize(principal);if(productId==null||!productId.matches("[A-Za-z0-9_-]{1,64}"))throw missing();
        var items=jdbc.query(SELECT+JOINS+" WHERE p.product_id=?",this::product,productId);if(items.isEmpty())throw missing();
        var content=jdbc.queryForMap("SELECT r.id,r.description,r.attributes FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id WHERE p.product_id=?",productId);
        var media=jdbc.query("SELECT ma.public_id,pm.external_https_url,pm.position,ma.state FROM product_media pm LEFT JOIN media_assets ma ON ma.id=pm.asset_id WHERE pm.revision_id=? ORDER BY pm.position",
                (r,n)->new Media(r.getString(1),r.getString(2),r.getInt(3),r.getString(4)),content.get("id"));
        return new Detail(items.get(0),(String)content.get("description"),json.readTree((String)content.get("attributes")),media);
    }
    @Transactional(readOnly=true)
    public List<Category> categories(AccountPrincipal principal){
        return categories(principal,false);
    }
    @Transactional(readOnly=true)
    public List<Category> categories(AccountPrincipal principal,boolean archived){
        authorize(principal);
        String where=archived?" WHERE c.archived_at IS NOT NULL":" WHERE c.archived_at IS NULL";
        var rows=jdbc.query("SELECT c.public_id,c.name,c.normalized_path,parent.public_id,c.state,c.archived_at IS NOT NULL FROM categories c LEFT JOIN categories parent ON parent.id=c.parent_id"+where+" ORDER BY c.id LIMIT 10001",
                (r,n)->new Category(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getBoolean(6)));
        if(rows.size()>10000)throw new CatalogRequestException(503,"CATALOG_TAXONOMY_LIMIT","Danh mục vượt giới hạn cấu hình; cần kiểm tra trước khi thao tác.");return rows;
    }
    @Transactional(readOnly=true)
    public Category category(AccountPrincipal principal,String categoryId){
        authorize(principal);
        CatalogAdminAuthorization.uuid(categoryId);
        var rows=jdbc.query("""
                SELECT c.public_id,c.name,c.normalized_path,parent.public_id,c.state,c.archived_at IS NOT NULL
                FROM categories c LEFT JOIN categories parent ON parent.id=c.parent_id WHERE c.public_id=?
                """, (r,n)->new Category(r.getString(1),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getBoolean(6)),categoryId);
        if(rows.isEmpty())throw new CatalogRequestException(404,"CATEGORY_NOT_FOUND","Không tìm thấy danh mục.");
        return rows.get(0);
    }
    private static CatalogRequestException missing(){return new CatalogRequestException(404,"PRODUCT_NOT_FOUND","Không tìm thấy sản phẩm.");}
}
