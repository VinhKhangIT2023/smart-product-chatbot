package thesis.webplatform;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.*;
import thesis.webplatform.catalog.admin.*;
import static thesis.webplatform.catalog.CatalogSourceReaderTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
@Transactional
class CatalogAdminIT {
    @Autowired CatalogAdminReadService adminCatalog;
    @Autowired CatalogAdminStockService stock;
    @Autowired CatalogAdminProductService productWrites;
    @Autowired CatalogAdminCategoryService categoryWrites;
    @Autowired thesis.webplatform.catalog.sync.CatalogSyncJobs syncJobs;
    @Autowired CatalogSourceReader reader;
    @Autowired CatalogImportService importer;
    @Autowired AccountService registration;
    @Autowired AccountRepository accounts;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @TempDir Path directory;
    AccountPrincipal admin,member,forced;
    String first,second;
    String generation,categoryRoot;
    final List<Long> fixtureFxIds=new ArrayList<>();
    Long previousFx;
    @BeforeEach void fixture() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isZero();
        admin=identity("ADMIN",false);member=identity("MEMBER",false);forced=identity("ADMIN",true);
        first="W10_A"+UUID.randomUUID().toString().replace("-","");second="W10_B"+UUID.randomUUID().toString().replace("-","");
        var a=row(first);a.put("title","Needle%_ <script>alert(1)</script>");a.put("brand","");
        categoryRoot="W10_"+UUID.randomUUID();a.put("category_path",categoryRoot+" > Leaf");a.put("leaf_category","Leaf");
        var b=row(second);b.put("title","Other product");b.put("category_path",categoryRoot+" > Leaf");b.put("leaf_category","Leaf");var path=directory.resolve("synthetic.csv");Files.writeString(path,csv(List.of(a,b),CatalogSourceReader.HEADERS));
        generation=importer.importSnapshot(reader.read(path,CatalogSourceReader.sha256(Files.readAllBytes(path))),10).generationId();
    }
    @AfterEach void removeOnlyCommittedOwnFixtures(){
        if(TransactionSynchronizationManager.isActualTransactionActive())return;
        new TransactionTemplate(transactions).execute(status->{
            // Test DB was empty before setup; capture only generations containing our exact fixture IDs/creator.
            var ownGenerations=jdbc.queryForList("SELECT DISTINCT gp.generation_id FROM generation_products gp JOIN products p ON p.id=gp.product_id WHERE p.product_id IN (?,?) OR p.created_by=? ORDER BY gp.generation_id DESC",Long.class,first,second,admin.id());
            for(long g:ownGenerations){jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_products WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_imports WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_generations WHERE id=?",g);}
            jdbc.update("DELETE FROM client_operations WHERE owner_scope=?","ADMIN:"+admin.id());
            jdbc.update("DELETE FROM catalog_admin_audit WHERE target_category_id IN (SELECT id FROM categories WHERE created_by=?)",admin.id());
            for(long p:jdbc.queryForList("SELECT id FROM products WHERE product_id IN (?,?) OR created_by=?",Long.class,first,second,admin.id())){
                jdbc.update("DELETE FROM catalog_admin_audit WHERE target_product_id=?",p);jdbc.update("DELETE FROM stock_movements WHERE product_id=?",p);jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",p);jdbc.update("DELETE FROM product_media WHERE revision_id IN (SELECT id FROM product_revisions WHERE product_id=?)",p);jdbc.update("DELETE FROM product_revisions WHERE product_id=?",p);jdbc.update("DELETE FROM inventory WHERE product_id=?",p);jdbc.update("DELETE FROM products WHERE id=?",p);
            }
            for(long cat:jdbc.queryForList("SELECT id FROM categories WHERE created_by=? ORDER BY id DESC",Long.class,admin.id()))jdbc.update("DELETE FROM categories WHERE id=?",cat);
            if(!fixtureFxIds.isEmpty()){jdbc.update("UPDATE fx_fetch_control SET last_snapshot_id=? WHERE id=1",previousFx);for(long fx:fixtureFxIds)jdbc.update("DELETE FROM fx_snapshots WHERE id=?",fx);}
            jdbc.update("DELETE FROM categories WHERE normalized_path=?",categoryRoot+" > Leaf");jdbc.update("DELETE FROM categories WHERE normalized_path=?",categoryRoot);
            for(long id:List.of(admin.id(),member.id(),forced.id())){jdbc.update("DELETE FROM account_tokens WHERE account_id=?",id);jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",id);jdbc.update("DELETE FROM accounts WHERE id=?",id);}return null;
        });
    }
    private AccountPrincipal identity(String role,boolean force){
        String address="w10-"+UUID.randomUUID()+"@example.invalid";registration.register(address,"Synthetic catalog operator","Synthetic-catalog-password","Synthetic-catalog-password");
        var account=accounts.findByEmailLogin(address).orElseThrow();long id=account.getId();
        jdbc.update("UPDATE accounts SET role=?,email_verified_at=UTC_TIMESTAMP(6),must_change_password=? WHERE id=?",role,force,id);
        entityManager.clear();return new AccountPrincipal(accounts.findById(id).orElseThrow());
    }
    private CatalogAdminReadService.Filter filter(String keyword,int page,int size){return new CatalogAdminReadService.Filter(keyword,null,null,null,page,size);}
    @Test void archivePreservesHistoryAndReplacesQueuedSnapshots() throws Exception {
        var parent=adminCatalog.categories(admin).stream().filter(c->c.parent_id()==null).findFirst().orElseThrow();
        var leaf=adminCatalog.categories(admin).stream().filter(c->c.parent_id()!=null).findFirst().orElseThrow();
        String parentUrl="/admin/categories/"+parent.category_id()+"/archive";
        String leafUrl="/admin/categories/"+leaf.category_id()+"/archive";
        mvc.perform(post(parentUrl).with(user(admin)).with(csrf())).andExpect(status().isConflict());
        mvc.perform(post(leafUrl).with(user(admin)).with(csrf())).andExpect(status().isConflict());

        var pending=categoryWrites.create(admin,new CatalogAdminCategoryService.Input(UUID.randomUUID().toString(),"Archive fixture",null),UUID.randomUUID().toString());
        for(String product:List.of(first,second)){
            String url="/admin/products/"+product+"/archive";
            mvc.perform(post(url).with(user(admin)).with(csrf()).param("expected_revision","2")).andExpect(status().isConflict());
            mvc.perform(post(url).with(user(admin)).with(csrf()).param("expected_revision","1")).andExpect(redirectedUrl("/admin/products"));
            mvc.perform(post(url).with(user(admin)).with(csrf()).param("expected_revision","1")).andExpect(redirectedUrl("/admin/products"));
        }
        mvc.perform(post(leafUrl).with(user(admin)).with(csrf())).andExpect(redirectedUrl("/admin/categories"));
        mvc.perform(post(parentUrl).with(user(admin)).with(csrf())).andExpect(redirectedUrl("/admin/categories"));
        assertThat(adminCatalog.list(admin,filter("",0,20)).total()).isZero();
        assertThat(adminCatalog.list(admin,new CatalogAdminReadService.Filter("",null,null,null,0,20,true)).items())
                .hasSize(2).allMatch(p->p.archived()&&p.disabled());
        assertThat(adminCatalog.categories(admin)).hasSize(1);
        assertThat(adminCatalog.categories(admin,true)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit WHERE action='ARCHIVE_PRODUCT'",Long.class)).isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit WHERE action='ARCHIVE_CATEGORY'",Long.class)).isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE public_id=?",String.class,pending.job_id())).isEqualTo("SUPERSEDED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products gp JOIN catalog_generations g ON g.id=gp.generation_id WHERE g.public_id=?",Long.class,generation)).isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory WHERE on_hand=10",Long.class)).isEqualTo(2L);
        long next=jdbc.queryForObject("SELECT generation_id FROM catalog_sync_jobs WHERE state='QUEUED'",Long.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products WHERE generation_id=?",Long.class,next)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,next)).isEqualTo(1L);
    }

    @Test void adminReadsPendingSourceAndBigintStockWithoutPublishingOrLosingPrecision() throws Exception {
        jdbc.update("UPDATE inventory SET on_hand=9007199254740993,reserved=1,stock_version=9223372036854775807 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",first);
        var result=adminCatalog.list(admin,filter("",0,20));assertThat(result.publication_state()).isEqualTo("BOOTSTRAP");assertThat(result.total()).isEqualTo(2);
        var detail=adminCatalog.detail(admin,first);assertThat(detail.product().on_hand()).isEqualTo("9007199254740993");assertThat(detail.product().available()).isEqualTo("9007199254740992");assertThat(detail.product().stock_version()).isEqualTo("9223372036854775807");assertThat(detail.product().published_revision()).isNull();
        assertThat(detail.attributes().size()).isEqualTo(39);assertThat(detail.attributes().get("brand").isNull()).isTrue();assertThat(detail.media()).isEmpty();assertThat(adminCatalog.categories(admin)).hasSize(2);
        mvc.perform(get("/api/admin/products/"+first).with(user(admin))).andExpect(status().isOk()).andExpect(jsonPath("$.data.product.on_hand").value("9007199254740993")).andExpect(jsonPath("$.data.storage_key").doesNotExist()).andExpect(header().string("Cache-Control",containsString("no-store")));
        mvc.perform(get("/api/products")).andExpect(status().isServiceUnavailable());assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();
    }
    @Test void guestMemberForcedAndStaleAdminCannotReadCatalogAdmin() throws Exception {
        for(String path:List.of("/admin/products","/api/admin/products","/api/admin/products/"+first,"/api/admin/categories")){
            mvc.perform(get(path)).andExpect(status().isUnauthorized());mvc.perform(get(path).with(user(member))).andExpect(status().isForbidden());
        }
        mvc.perform(get("/admin/products").servletPath("/admin/products").with(user(forced))).andExpect(status().isForbidden());
        jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",admin.id());entityManager.clear();
        assertThatThrownBy(()->adminCatalog.list(admin,filter("",0,20))).isInstanceOf(CatalogRequestException.class).hasMessage("Phiên đăng nhập đã hết hiệu lực.");
        mvc.perform(post("/api/admin/products").with(user(member)).with(csrf())).andExpect(status().isForbidden());
    }
    @Test void literalWildcardPagingCaseFiltersAndHtmlEscapingPreservePendingState() throws Exception {
        assertThat(adminCatalog.list(admin,filter("%_",0,20)).items()).extracting(CatalogAdminReadService.Product::product_id).containsExactly(first);
        assertThat(adminCatalog.list(admin,filter(first,0,20)).items()).extracting(CatalogAdminReadService.Product::product_id).containsExactly(first);
        assertThat(adminCatalog.list(admin,filter("",1,1)).items()).extracting(CatalogAdminReadService.Product::product_id).containsExactly(second);
        assertThat(adminCatalog.list(admin,filter("",Integer.MAX_VALUE,100)).items()).isEmpty();
        mvc.perform(get("/admin/products").with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("&lt;script&gt;"))).andExpect(content().string(not(containsString("<script>alert(1)</script>")))).andExpect(content().string(containsString("Chưa công bố")));
        assertThatThrownBy(()->adminCatalog.detail(admin,first.toLowerCase(Locale.ROOT))).isInstanceOf(CatalogRequestException.class);
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",first);
        assertThat(adminCatalog.list(admin,new CatalogAdminReadService.Filter("","DATASET1",true,null,0,20)).items()).hasSize(1);
        mvc.perform(get("/api/admin/categories").with(user(admin))).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2));
    }
    @Test void unicodeKeywordSearchesTitlesWithoutCoercingAsciiProductIds() throws Exception {
        jdbc.update("UPDATE product_revisions SET title=? WHERE id=(SELECT desired_revision_id FROM products WHERE product_id=?)","Sản phẩm demo W10 🍚 %_!",first);
        for(String keyword:List.of("Sản phẩm demo W10","🍚","W10 🍚 %_!")) {
            assertThat(adminCatalog.list(admin,filter(keyword,0,20)).items()).extracting(CatalogAdminReadService.Product::product_id).containsExactly(first);
            mvc.perform(get("/api/admin/products").param("keyword",keyword).with(user(admin))).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
            mvc.perform(get("/admin/products").param("keyword",keyword).with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("Sản phẩm demo W10")));
        }
        assertThat(adminCatalog.list(admin,filter("🍚".repeat(200),0,20)).items()).isEmpty();
        assertThat(adminCatalog.list(admin,filter(first.toLowerCase(Locale.ROOT),0,20)).items()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isZero();
    }
    @Test void malformedFiltersReturnSafeErrorsWithoutDatabaseMutation() throws Exception {
        for(var entry:Map.of("page","2147483648","size","101","source","INVALID","disabled","1","category_id","not-a-uuid","unexpected","x").entrySet()){
            mvc.perform(get("/api/admin/products").param(entry.getKey(),entry.getValue()).with(user(admin))).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("INVALID_CATALOG_INPUT"));
        }
        mvc.perform(get("/api/admin/products").param("keyword","🍚".repeat(201)).with(user(admin))).andExpect(status().isUnprocessableEntity());
        assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(20);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM admin_audit",Long.class)).isZero();
    }
    private String request(){return UUID.randomUUID().toString();}
    private tools.jackson.databind.node.ObjectNode productBody(String key,String title){
        String category=adminCatalog.categories(admin).stream().filter(c->c.parent_id()!=null).findFirst().orElseThrow().category_id();
        return json.createObjectNode().put("operation_key",key).put("title",title).put("category_id",category).put("pricing_mode","FIXED_VND").put("fixed_price_vnd","1000").put("initial_stock",3);
    }
    @Test void uuidCollisionRegeneratesOnlyNewIdentityWithoutOverwritingExistingProduct(){
        var existing=productWrites.create(admin,productBody(request(),"First UUID product"),request());var body=productBody(request(),"Second UUID product");String requestId=request();UUID collision=UUID.fromString(existing.product_id()),candidate=UUID.randomUUID(),generation=UUID.randomUUID(),job=UUID.randomUUID();
        try(var ids=org.mockito.Mockito.mockStatic(UUID.class,org.mockito.Mockito.CALLS_REAL_METHODS)){
            ids.when(UUID::randomUUID).thenReturn(collision,candidate,generation,job);
            var created=productWrites.create(admin,body,requestId);assertThat(created.product_id()).isEqualTo(candidate.toString());assertThat(created.generation_id()).isEqualTo(generation.toString());
        }
        assertThat(adminCatalog.detail(admin,existing.product_id()).product().title()).isEqualTo("First UUID product");assertThat(adminCatalog.detail(admin,first).product().source()).isEqualTo("DATASET1");
    }
    private void fixtureFx(String rate){
        if(fixtureFxIds.isEmpty())previousFx=jdbc.queryForObject("SELECT last_snapshot_id FROM fx_fetch_control WHERE id=1",Long.class);
        String id=request();var now=java.time.LocalDateTime.ofInstant(java.time.Instant.now(),java.time.ZoneOffset.UTC);
        jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) VALUES(?,'Synthetic W10','USD','VND',?,?,?,?,'VALIDATED')",id,new java.math.BigDecimal(rate),now.minusHours(1),now,UUID.randomUUID().toString().replace("-","").repeat(2));
        long key=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,id);fixtureFxIds.add(key);jdbc.update("UPDATE fx_fetch_control SET last_snapshot_id=? WHERE id=1",key);
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void roundedZeroAndOverflowPricesRollBackWholeMutationInsteadOfDroppingProducts(){
        fixtureFx("100");var tiny=productBody(request(),"Tiny USD").put("pricing_mode","USD_DERIVED").put("source_price_usd","0.000000000001").putNull("fixed_price_vnd");
        assertThatThrownBy(()->productWrites.create(admin,tiny,request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("CATALOG_PRICE_OUT_OF_RANGE"));
        fixtureFx("999999999999");var huge=productBody(request(),"Huge USD").put("pricing_mode","USD_DERIVED").put("source_price_usd","999999999999.999999999999").putNull("fixed_price_vnd");
        assertThatThrownBy(()->productWrites.create(admin,huge,request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("CATALOG_PRICE_OUT_OF_RANGE"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(20);
    }
    @Test void productCreateRetryAndEditKeepIdentitySourceRevisionAndOriginalReceipt(){
        String key=request();var body=productBody(key,"Demo <script>safe</script>");body.put("description","Original description");body.putObject("attributes").put("brand","Demo brand").put("color_raw","Navy blue");body.putArray("media").addObject().put("external_https_url","https://example.invalid/product.jpg").put("position",0);
        var created=productWrites.create(admin,body,request());assertThat(UUID.fromString(created.product_id()).version()).isEqualTo(4);assertThat(created.state()).isEqualTo("PENDING");assertThat(created.revision()).isEqualTo("1");
        var retry=body.deepCopy();retry.put("fixed_price_vnd","01000");assertThat(productWrites.create(admin,retry,request())).isEqualTo(created);
        var before=adminCatalog.detail(admin,created.product_id());assertThat(before.product().source()).isEqualTo("ADMIN");assertThat(before.product().on_hand()).isEqualTo("3");assertThat(before.attributes().path("color").isNull()).isTrue();assertThat(before.attributes().path("color_raw").asString()).isEqualTo("Navy blue");assertThat(before.attributes().path("embedding_text").isNull()).isTrue();assertThat(before.media()).hasSize(1);
        var patch=json.createObjectNode().put("expected_revision",1).put("title","Revised title").putNull("description");patch.putObject("attributes").putNull("brand");var changed=productWrites.edit(admin,created.product_id(),patch,request());assertThat(changed.product_id()).isEqualTo(created.product_id());assertThat(changed.revision()).isEqualTo("2");
        var current=adminCatalog.detail(admin,created.product_id());assertThat(current.description()).isNull();assertThat(current.attributes().path("brand").isNull()).isTrue();assertThat(current.attributes().path("color_raw").asString()).isEqualTo("Navy blue");assertThat(current.media()).isEqualTo(before.media());assertThat(current.product().on_hand()).isEqualTo("3");
        assertThat(jdbc.queryForObject("SELECT title FROM product_revisions r JOIN products p ON p.id=r.product_id WHERE p.product_id=? AND revision_no=1",String.class,created.product_id())).isEqualTo("Demo <script>safe</script>");
        assertThat(productWrites.create(admin,body,request())).isEqualTo(created);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations WHERE kind='CREATE_PRODUCT'",Long.class)).isEqualTo(1);
        assertThatThrownBy(()->productWrites.create(admin,body.deepCopy().put("title","Changed retry"),request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("OPERATION_KEY_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();
    }
    @Test void datasetEditKeepsRawSourceArtifactAndNoopOrStaleCannotCreateRevision(){
        var original=adminCatalog.detail(admin,first);long revision=jdbc.queryForObject("SELECT desired_revision_id FROM products WHERE product_id=?",Long.class,first);String raw=jdbc.queryForObject("SELECT attributes FROM product_revisions WHERE id=?",String.class,revision),hash=jdbc.queryForObject("SELECT source_artifact_hash FROM product_revisions WHERE id=?",String.class,revision);
        var noop=productWrites.edit(admin,first,json.createObjectNode().put("expected_revision",1),request());assertThat(noop.state()).isEqualTo("UNCHANGED");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isZero();
        var patch=json.createObjectNode().put("expected_revision",1).put("description","Manual description");var changed=productWrites.edit(admin,first,patch,request());assertThat(changed.revision()).isEqualTo("2");assertThat(adminCatalog.detail(admin,first).product().source()).isEqualTo("DATASET1");assertThat(adminCatalog.detail(admin,first).product().title()).isEqualTo(original.product().title());
        assertThat(jdbc.queryForObject("SELECT attributes FROM product_revisions WHERE id=?",String.class,revision)).isEqualTo(raw);assertThat(jdbc.queryForObject("SELECT source_artifact_hash FROM product_revisions WHERE id=?",String.class,revision)).isEqualTo(hash);assertThat(jdbc.queryForObject("SELECT actor_id FROM product_revisions WHERE product_id=(SELECT id FROM products WHERE product_id=?) AND revision_no=2",Long.class,first)).isEqualTo(admin.id());
        assertThat(adminCatalog.detail(admin,first).attributes().path("embedding_text").isNull()).isTrue();assertThat(adminCatalog.detail(admin,first).attributes().path("size_dim1_cm").isNull()).isTrue();
        assertThatThrownBy(()->productWrites.edit(admin,first,patch,request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("PRODUCT_REVISION_CONFLICT"));
        var untouched=productWrites.edit(admin,first,json.createObjectNode().put("expected_revision",2).put("description","Manual description"),request());assertThat(untouched.state()).isEqualTo("UNCHANGED");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(1);
    }
    @Test void priceModeChangesAndRawOnlyAttributesAreValidatedAgainstCompleteRevision(){
        var created=productWrites.create(admin,productBody(request(),"Price modes"),request());
        for(var invalid:List.of(json.createObjectNode().put("expected_revision",1).put("pricing_mode","USD_DERIVED"),json.createObjectNode().put("expected_revision",1).putNull("title"),json.createObjectNode().put("expected_revision",1).putNull("category_id"),json.createObjectNode().put("expected_revision",0)))assertThatThrownBy(()->productWrites.edit(admin,created.product_id(),invalid,request())).isInstanceOf(CatalogRequestException.class);
        var unknown=json.createObjectNode().put("expected_revision",1);unknown.putObject("attributes").put("size_dim1_cm","10");assertThatThrownBy(()->productWrites.edit(admin,created.product_id(),unknown,request())).isInstanceOf(CatalogRequestException.class);
        var usd=json.createObjectNode().put("expected_revision",1).put("pricing_mode","USD_DERIVED").put("source_price_usd","12.345678901234");assertThat(productWrites.edit(admin,created.product_id(),usd,request()).revision()).isEqualTo("2");assertThat(adminCatalog.detail(admin,created.product_id()).product().fixed_price_vnd()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products gp JOIN products p ON p.id=gp.product_id WHERE p.product_id=? AND gp.effective_price_vnd IS NULL AND gp.sellable=FALSE",Long.class,created.product_id())).isEqualTo(1);
        var fixed=json.createObjectNode().put("expected_revision",2).put("pricing_mode","FIXED_VND").put("fixed_price_vnd","9007199254740993");assertThat(productWrites.edit(admin,created.product_id(),fixed,request()).revision()).isEqualTo("3");assertThat(adminCatalog.detail(admin,created.product_id()).product().fixed_price_vnd()).isEqualTo("9007199254740993");
        for(String invalid:List.of("0","-1","1.0","1e3","100000000000000000000"))assertThatThrownBy(()->productWrites.create(admin,productBody(request(),"Invalid price").put("fixed_price_vnd",invalid),request())).isInstanceOf(CatalogRequestException.class);
    }
    @Test void mediaExternalXorCountPositionsAndAbsentOrEmptyPatchAreEnforced() throws Exception {
        var body=productBody(request(),"Media catalog");var images=body.putArray("media");for(int position=0;position<10;position++)images.addObject().put("position",position).put("external_https_url","https://example.invalid/"+position+".png");
        var result=productWrites.create(admin,body,request());assertThat(adminCatalog.detail(admin,result.product_id()).media()).hasSize(10);
        mvc.perform(get("/admin/products").param("keyword",result.product_id()).with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("src=\"https://example.invalid/0.png\""))).andExpect(content().string(not(containsString("src=\"https://example.invalid/1.png\""))));
        var overflow=body.deepCopy();overflow.put("operation_key",request());overflow.withArray("media").addObject().put("position",0).put("external_https_url","https://example.invalid/extra.png");assertThatThrownBy(()->productWrites.create(admin,overflow,request())).isInstanceOf(CatalogRequestException.class);
        for(String invalid:List.of("[{\"position\":0,\"asset_id\":\""+request()+"\",\"external_https_url\":\"https://example.invalid/a\"}]","[{\"position\":0,\"external_https_url\":\"http://127.0.0.1/a\"}]","[{\"position\":10,\"external_https_url\":\"https://example.invalid/a\"}]","[{\"position\":0,\"external_https_url\":\"https://example.invalid/a\"},{\"position\":0,\"external_https_url\":\"https://example.invalid/b\"}]")){
            var candidate=productBody(request(),"Invalid media");candidate.set("media",json.readTree(invalid));assertThatThrownBy(()->productWrites.create(admin,candidate,request())).isInstanceOf(CatalogRequestException.class);
        }
        var clear=json.createObjectNode().put("expected_revision",1);clear.putArray("media");assertThat(productWrites.edit(admin,result.product_id(),clear,request()).revision()).isEqualTo("2");assertThat(adminCatalog.detail(admin,result.product_id()).media()).isEmpty();
        mvc.perform(get("/admin/products").param("keyword",result.product_id()).with(user(admin))).andExpect(status().isOk()).andExpect(content().string(not(containsString("src=\"https://example.invalid/0.png\"")))).andExpect(content().string(containsString("Chưa có ảnh xem được")));
        var unavailable=productBody(request(),"Unconfigured media");unavailable.putArray("media").addObject().put("asset_id",request()).put("position",0);assertThatThrownBy(()->productWrites.create(admin,unavailable,request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("MEDIA_SERVICE_UNAVAILABLE"));
    }
    @Test void disableOverlayPreservesStockRevisionAndIsNoopOnRepeat(){
        jdbc.update("UPDATE inventory SET reserved=2 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",first);
        var result=productWrites.disable(admin,first,json.createObjectNode().put("expected_revision",1),request());assertThat(result.disabled()).isTrue();assertThat(result.revision()).isEqualTo("1");assertThat(adminCatalog.detail(admin,first).product().reserved()).isEqualTo("2");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products gp JOIN products p ON p.id=gp.product_id WHERE p.product_id=? AND gp.sellable=TRUE",Long.class,first)).isZero();
        assertThat(productWrites.disable(admin,first,json.createObjectNode().put("expected_revision",1),request()).state()).isEqualTo("UNCHANGED");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isZero();
        assertThatThrownBy(()->productWrites.disable(admin,first,json.createObjectNode().put("expected_revision",2),request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("PRODUCT_REVISION_CONFLICT"));
    }
    @Test void productHttpFormsStrictBodyAndPermissionKeepPendingPrivate() throws Exception {
        var body=productBody(request(),"HTTP <script>safe</script>");String raw=json.writeValueAsString(body);
        mvc.perform(post("/api/admin/products").with(user(admin)).contentType("application/json").content(raw)).andExpect(status().isForbidden());mvc.perform(post("/api/admin/products").with(user(member)).with(csrf()).contentType("application/json").content(raw)).andExpect(status().isForbidden());mvc.perform(post("/api/admin/products").with(csrf()).contentType("application/json").content(raw)).andExpect(status().isUnauthorized());
        for(String invalid:List.of("{}",raw+"{}",raw.replace("\"initial_stock\":3","\"initial_stock\":3.0"),raw.replace("\"initial_stock\":3","\"initial_stock\":\"3\""),raw.replace("\"initial_stock\":3","\"initial_stock\":9223372036854775808")))mvc.perform(post("/api/admin/products").with(user(admin)).with(csrf()).contentType("application/json").content(invalid)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/admin/products").with(user(admin)).with(csrf()).contentType("application/json").content(raw+" ".repeat(512*1024))).andExpect(status().is(413));
        var result=mvc.perform(post("/api/admin/products").with(user(admin)).with(csrf()).contentType("application/json").content(raw)).andExpect(status().isCreated()).andReturn();String code=json.readTree(result.getResponse().getContentAsString()).path("data").path("product_id").asString();
        mvc.perform(get("/admin/products/new").with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("initial_stock"))).andExpect(content().string(containsString("operation_key"))).andExpect(content().string(containsString("_csrf")));
        mvc.perform(get("/admin/products/"+code+"/edit").with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("expected_revision"))).andExpect(content().string(containsString("HTTP &lt;script&gt;safe&lt;/script&gt;"))).andExpect(content().string(not(containsString("name=\"initial_stock\""))));
        mvc.perform(patch("/api/admin/products/"+code).with(user(admin)).with(csrf()).contentType("application/json").content("{\"expected_revision\":1,\"description\":\"Updated\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.revision").value("2"));
        mvc.perform(patch("/api/admin/products/"+code).with(user(admin)).with(csrf()).contentType("application/json").content("{\"expected_revision\":1}")).andExpect(status().isConflict());mvc.perform(get("/api/products/"+code)).andExpect(status().isNotFound());
        mvc.perform(post("/admin/products/"+code+"/edit").with(user(admin)).with(csrf()).param("expected_revision","1").param("title","Stale form").param("category_id",body.path("category_id").asString()).param("pricing_mode","FIXED_VND").param("fixed_price_vnd","1000")).andExpect(status().isConflict()).andExpect(content().string(containsString("Tải lại danh sách sản phẩm"))).andExpect(content().string(not(containsString("Mật khẩu tạm"))));
        mvc.perform(post("/admin/products/"+code+"/disable").with(user(admin)).with(csrf()).param("expected_revision","2")).andExpect(status().is3xxRedirection());
    }
    @Test void nativeCreateAndEditReturnToNameSearchWithUnicodeBoundAndStableProductIdentity() throws Exception {
        String title="Sản phẩm demo 🍚 %_! <b>safe</b>",category=productBody(request(),title).path("category_id").asString();
        var created=mvc.perform(post("/admin/products").with(user(admin)).with(csrf()).param("operation_key",request()).param("title",title).param("category_id",category).param("pricing_mode","FIXED_VND").param("fixed_price_vnd","25000").param("initial_stock","3")).andExpect(status().is3xxRedirection()).andReturn();
        String query=java.net.URLDecoder.decode(java.net.URI.create(created.getResponse().getRedirectedUrl()).getRawQuery(),java.nio.charset.StandardCharsets.UTF_8);
        assertThat(query).isEqualTo("keyword="+title);
        var products=adminCatalog.list(admin,filter(title,0,20));assertThat(products.items()).hasSize(1);String id=products.items().get(0).product_id();
        mvc.perform(get("/admin/products").param("keyword",title).with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("Mã sản phẩm: "+id))).andExpect(content().string(containsString("&lt;b&gt;safe&lt;/b&gt;"))).andExpect(content().string(not(containsString("<b>safe</b>"))));
        // Product titles allow 600 codepoints; the redirect must still fit the 200-codepoint filter.
        String renamed="🍚".repeat(201)+" cuối";
        var edited=mvc.perform(post("/admin/products/"+id+"/edit").with(user(admin)).with(csrf()).param("expected_revision","1").param("title",renamed).param("category_id",category).param("pricing_mode","FIXED_VND").param("fixed_price_vnd","26000")).andExpect(status().is3xxRedirection()).andReturn();
        String keyword=java.net.URLDecoder.decode(java.net.URI.create(edited.getResponse().getRedirectedUrl()).getRawQuery(),java.nio.charset.StandardCharsets.UTF_8).substring("keyword=".length());
        assertThat(keyword).isEqualTo("🍚".repeat(200));
        mvc.perform(get("/admin/products").param("keyword",keyword).with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("Mã sản phẩm: "+id)));
        var detail=adminCatalog.detail(admin,id).product();assertThat(detail.title()).isEqualTo(renamed);assertThat(detail.revision()).isEqualTo("2");assertThat(detail.fixed_price_vnd()).isEqualTo("26000");assertThat(detail.on_hand()).isEqualTo("3");assertThat(detail.stock_version()).isEqualTo("0");
    }
    @Test void productRetryStillReturnsReceiptDuringPublicationErrorButNewMutationWaits(){
        var body=productBody(request(),"Completed operation");var result=productWrites.create(admin,body,request());jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");assertThat(productWrites.create(admin,body,request())).isEqualTo(result);
        assertThatThrownBy(()->productWrites.create(admin,productBody(request(),"New mutation"),request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("CATALOG_PUBLICATION_BUSY"));
        jdbc.update("UPDATE accounts SET role='MEMBER',security_revision=security_revision+1 WHERE id=?",admin.id());assertThatThrownBy(()->productWrites.create(admin,body,request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("SESSION_EXPIRED"));
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void productAuditFailureRollsBackInventoryRevisionMediaJobAndOperation(){
        var body=productBody(request(),"Committed first");String event=request();productWrites.create(admin,body,event);
        long products=jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class),revisions=jdbc.queryForObject("SELECT COUNT(*) FROM product_revisions",Long.class),generations=jdbc.queryForObject("SELECT COUNT(*) FROM catalog_generations",Long.class);
        assertThatThrownBy(()->productWrites.create(admin,productBody(request(),"Rolled back second"),event)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isEqualTo(products);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_revisions",Long.class)).isEqualTo(revisions);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_generations",Long.class)).isEqualTo(generations);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations WHERE kind='CREATE_PRODUCT'",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(23);
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void simultaneousProductCreateRetryAndRevisionEditsCommitOnlyOneEffect() throws Exception {
        var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);var body=productBody(request(),"Concurrent product");
        try{
            Callable<CatalogAdminProductWrites.Changed> create=()->{start.await(10,TimeUnit.SECONDS);return productWrites.create(admin,body,request());};var a=pool.submit(create);var b=pool.submit(create);start.countDown();var first=a.get(20,TimeUnit.SECONDS);assertThat(b.get(20,TimeUnit.SECONDS)).isEqualTo(first);
            var edits=new ArrayList<Future<String>>();var editStart=new CountDownLatch(1);for(String title:List.of("Edit A","Edit B"))edits.add(pool.submit(()->{editStart.await(10,TimeUnit.SECONDS);try{productWrites.edit(admin,first.product_id(),json.createObjectNode().put("expected_revision",1).put("title",title),request());return "COMMITTED";}catch(CatalogRequestException e){return e.code();}}));editStart.countDown();assertThat(List.of(edits.get(0).get(20,TimeUnit.SECONDS),edits.get(1).get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder("COMMITTED","PRODUCT_REVISION_CONFLICT");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(2);assertThat(adminCatalog.detail(admin,first.product_id()).product().revision()).isEqualTo("2");
        }finally{start.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    private CatalogAdminCategoryService.Input categoryInput(String key,String name,String parent){return new CatalogAdminCategoryService.Input(key,name,parent);}
    @Test void categoryCreationIsPendingAtomicIdempotentAndKeepsOldTaxonomySnapshot(){
        String parent=adminCatalog.categories(admin).stream().filter(c->c.parent_id()==null).findFirst().orElseThrow().category_id(),key=request();
        long original=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,generation);
        var result=categoryWrites.create(admin,categoryInput(key,"  Đồ bếp 🍚  ",parent),request());
        assertThat(result.state()).isEqualTo("PENDING");assertThat(categoryWrites.create(admin,categoryInput(key,"Đồ bếp 🍚",parent),request())).isEqualTo(result);
        var category=adminCatalog.categories(admin).stream().filter(c->c.category_id().equals(result.category_id())).findFirst().orElseThrow();assertThat(category.normalized_path()).isEqualTo(categoryRoot+" > Đồ bếp 🍚");
        long current=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,result.generation_id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,original)).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,current)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(1);assertThat(syncJobs.claimDue()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs",java.time.LocalDateTime.class)).isNull();assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT after_safe FROM catalog_admin_audit",String.class)).doesNotContain("Đồ bếp","name","path");
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(key,"Different",parent),request())).isInstanceOf(CatalogRequestException.class).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("OPERATION_KEY_CONFLICT"));
        var next=categoryWrites.create(admin,categoryInput(request(),"Another",null),request());long nextId=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,next.generation_id());assertThat(jdbc.queryForObject("SELECT parent_id FROM catalog_generations WHERE id=?",Long.class,nextId)).isEqualTo(current);
    }
    @Test void categoryPathDuplicatesCyclesInvalidParentAndUnicodeBoundsAreRejected(){
        String parent=adminCatalog.categories(admin).stream().filter(c->c.parent_id()==null).findFirst().orElseThrow().category_id();
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(request(),"Leaf",parent),request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("CATEGORY_PATH_CONFLICT"));
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(request(),"Child",request()),request())).satisfies(e->assertThat(((CatalogRequestException)e).status()).isEqualTo(404));
        for(String value:List.of("", "A > B","A\nB","🍚".repeat(256),"\ud800"))assertThatThrownBy(()->categoryInput(request(),value,null)).isInstanceOf(CatalogRequestException.class);
        assertThat(categoryInput(request(),"🍚".repeat(255),null).name().codePointCount(0,510)).isEqualTo(255);
        jdbc.update("UPDATE categories SET parent_id=id WHERE public_id=?",parent);
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(request(),"Child",parent),request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("CATEGORY_CYCLE"));
        jdbc.update("UPDATE categories SET parent_id=NULL,normalized_path=REPEAT('x',8190) WHERE public_id=?",parent);
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(request(),"Child",parent),request())).isInstanceOf(CatalogRequestException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations",Long.class)).isZero();
    }
    @Test void categoryHttpEnforcesCsrfCurrentRoleStrictBodyAndEscapedForm() throws Exception {
        String body=json.writeValueAsString(Map.of("operation_key",request(),"name","<script demo"));
        mvc.perform(post("/api/admin/categories").with(user(admin)).contentType("application/json").content(body)).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/categories").with(user(member)).with(csrf()).contentType("application/json").content(body)).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/categories").with(csrf()).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        for(String invalid:List.of("{}",body+"{}",body.replace("\"name\":","\"other\":"),"{\"operation_key\":null,\"name\":\"Demo\"}","{\"operation_key\":\""+request()+"\",\"name\":\"Demo\",\"parent_id\":1}"))mvc.perform(post("/api/admin/categories").with(user(admin)).with(csrf()).contentType("application/json").content(invalid)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/admin/categories").with(user(admin)).with(csrf()).contentType("application/json").content(body+" ".repeat(4097))).andExpect(status().is(413));
        mvc.perform(post("/api/admin/categories").with(user(admin)).with(csrf()).contentType("application/json").content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.data.state").value("PENDING"));
        mvc.perform(get("/admin/products").with(user(admin))).andExpect(status().isOk()).andExpect(content().string(containsString("&lt;script demo"))).andExpect(content().string(not(containsString("<script demo"))));
        mvc.perform(post("/admin/categories").with(user(admin)).with(csrf()).param("operation_key",request()).param("name","HTML Category").param("parent_id","")).andExpect(status().is3xxRedirection());
        var cached=accounts.findById(admin.id()).orElseThrow();jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",admin.id());
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(request(),"Forbidden",null),request())).satisfies(e->assertThat(((CatalogRequestException)e).code()).isEqualTo("SESSION_EXPIRED"));
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void categoryOuterRollbackAndAuditFailureLeaveNoCategoryGenerationJobOrOperation(){
        long before=jdbc.queryForObject("SELECT COUNT(*) FROM catalog_generations",Long.class);
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->{categoryWrites.create(admin,categoryInput(request(),"Outer rollback",null),request());throw new IllegalStateException("synthetic category rollback");})).hasMessageContaining("synthetic category rollback");
        String event=request();categoryWrites.create(admin,categoryInput(request(),"First",null),event);
        assertThatThrownBy(()->categoryWrites.create(admin,categoryInput(request(),"Audit failure",null),event)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM categories WHERE created_by=?",Long.class,admin.id())).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_generations",Long.class)).isEqualTo(before+1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations",Long.class)).isEqualTo(1);
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void simultaneousCategoryRetryCreatesOneCategoryAndReturnsOneStableReceipt() throws Exception {
        var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);String key=request();
        try{
            Callable<CatalogAdminCategoryService.Created> action=()->{if(!start.await(10,TimeUnit.SECONDS))throw new IllegalStateException("barrier timeout");return categoryWrites.create(admin,categoryInput(key,"Concurrent retry",null),request());};
            var a=pool.submit(action);var b=pool.submit(action);start.countDown();assertThat(a.get(20,TimeUnit.SECONDS)).isEqualTo(b.get(20,TimeUnit.SECONDS));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM client_operations",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(1);
        }finally{start.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    private CatalogAdminStockService.Input input(long onHand,long version){return new CatalogAdminStockService.Input(onHand,version,"Nhập tồn demo");}
    @Test void stockNoopReservedStaleAndVersionOverflowFailWithoutMovement() {
        assertThat(stock.adjust(admin,first,input(10,0),request()).stock_version()).isEqualTo("0");
        jdbc.update("UPDATE inventory SET reserved=7 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",first);
        assertThatThrownBy(()->stock.adjust(admin,first,input(6,0),request())).isInstanceOf(CatalogRequestException.class).hasMessageContaining("đang giữ");
        var result=stock.adjust(admin,first,input(7,0),request());assertThat(result.available()).isEqualTo("0");assertThat(result.reserved()).isEqualTo("7");assertThat(result.stock_version()).isEqualTo("1");
        assertThatThrownBy(()->stock.adjust(admin,first,input(8,0),request())).isInstanceOf(CatalogRequestException.class).hasMessageContaining("đã thay đổi");
        jdbc.update("UPDATE inventory SET stock_version=9223372036854775807 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",first);
        assertThatThrownBy(()->stock.adjust(admin,first,input(8,Long.MAX_VALUE),request())).isInstanceOf(CatalogRequestException.class).hasMessageContaining("giới hạn");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(1);
    }
    @Test void stockHttpStrictTypesCsrfRoleAndRequestCorrelationAreEnforced() throws Exception {
        String path="/api/admin/products/"+first+"/stock";
        mvc.perform(post(path).contentType("application/json").content("{}").with(user(admin))).andExpect(status().isForbidden());mvc.perform(post(path).with(user(member)).with(csrf())).andExpect(status().isForbidden());
        for(String body:List.of("{}","{\"on_hand\":11.0,\"expected_stock_version\":0,\"reason\":\"demo\"}","{\"on_hand\":\"11\",\"expected_stock_version\":0,\"reason\":\"demo\"}","{\"on_hand\":9223372036854775808,\"expected_stock_version\":0,\"reason\":\"demo\"}","{\"on_hand\":-1,\"expected_stock_version\":0,\"reason\":\"demo\"}","{\"on_hand\":11,\"expected_stock_version\":0,\"reason\":null}"))mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("application/json").content(body)).andExpect(status().isUnprocessableEntity());
        var response=mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("application/json").content("{\"on_hand\":11,\"expected_stock_version\":0,\"reason\":\"Nhập hàng demo\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.on_hand").value("11")).andReturn();
        String id=json.readTree(response.getResponse().getContentAsString()).path("request_id").asString();assertThat(jdbc.queryForObject("SELECT request_id FROM catalog_admin_audit",String.class)).isEqualTo(id);assertThat(jdbc.queryForObject("SELECT event_key FROM stock_movements",String.class)).isEqualTo(id);
        String valid="{\"on_hand\":11,\"expected_stock_version\":1,\"reason\":\"demo\"}";
        mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("application/json").content(valid+" ".repeat(4096-valid.length()))).andExpect(status().isOk());
        mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("application/json").content(valid+" ".repeat(4097-valid.length()))).andExpect(status().is(413)).andExpect(jsonPath("$.error.code").value("CATALOG_REQUEST_TOO_LARGE"));
        for(String malformed:List.of(valid+"{}","{\"on_hand\":11,\"on_hand\":12,\"expected_stock_version\":1,\"reason\":\"demo\"}"))mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("application/json").content(malformed)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("application/json").content(new byte[]{(byte)0xff})).andExpect(status().isUnprocessableEntity());
        mvc.perform(post(path).with(user(admin)).with(csrf()).contentType("text/plain").content(valid)).andExpect(status().is(415));
        String audit=jdbc.queryForObject("SELECT after_safe FROM catalog_admin_audit",String.class);assertThat(audit).doesNotContain("reason","email","Nhập hàng");
        mvc.perform(post("/admin/products/"+first+"/stock").with(user(admin)).with(csrf()).param("on_hand","12").param("expected_stock_version","1").param("reason","Demo")).andExpect(status().is3xxRedirection());
    }
    @Test void stockCurrentReadRejectsStaleActorEvenWhenJpaAccountWasCached(){
        var cached=accounts.findById(admin.id()).orElseThrow();assertThat(cached.getRole()).isEqualTo(Account.Role.ADMIN);
        jdbc.update("UPDATE accounts SET role='MEMBER',security_revision=security_revision+1 WHERE id=?",admin.id());
        assertThatThrownBy(()->stock.adjust(admin,first,input(12,0),request())).isInstanceOf(CatalogRequestException.class).hasMessageContaining("hết hiệu lực");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isZero();
        assertThatThrownBy(()->new CatalogAdminStockService.Input(1,0,"🍚".repeat(201))).isInstanceOf(CatalogRequestException.class);assertThat(new CatalogAdminStockService.Input(1,0,"🍚".repeat(200)).reason().codePointCount(0,400)).isEqualTo(200);
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void stockOuterRollbackAndDuplicateMovementKeyNeverLeavePartialInventory(){
        var tx=new TransactionTemplate(transactions);
        assertThatThrownBy(()->tx.execute(status->{stock.adjust(admin,first,input(13,0),request());throw new IllegalStateException("synthetic after-stock failure");})).hasMessageContaining("synthetic after-stock");
        assertThat(adminCatalog.detail(admin,first).product().on_hand()).isEqualTo("10");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isZero();
        String event=request();stock.adjust(admin,first,input(11,0),event);
        assertThatThrownBy(()->stock.adjust(admin,first,input(12,1),event)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(adminCatalog.detail(admin,first).product().on_hand()).isEqualTo("11");assertThat(adminCatalog.detail(admin,first).product().stock_version()).isEqualTo("1");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isEqualTo(1);
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void twoTransactionsWithSameStockVersionAllowOnlyOneAdjustment() throws Exception {
        var pool=Executors.newFixedThreadPool(2);var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
        try{
            var futures=new ArrayList<Future<String>>();for(long value:List.of(11L,12L))futures.add(pool.submit(()->{ready.countDown();if(!start.await(10,TimeUnit.SECONDS))throw new IllegalStateException("barrier timeout");try{stock.adjust(admin,first,input(value,0),request());return "COMMITTED";}catch(CatalogRequestException e){return e.code();}}));
            assertThat(ready.await(10,TimeUnit.SECONDS)).isTrue();start.countDown();assertThat(List.of(futures.get(0).get(20,TimeUnit.SECONDS),futures.get(1).get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder("COMMITTED","STOCK_VERSION_CONFLICT");
            var result=adminCatalog.detail(admin,first).product();assertThat(result.on_hand()).isIn("11","12");assertThat(result.stock_version()).isEqualTo("1");assertThat(result.reserved()).isEqualTo("0");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isEqualTo(1);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_admin_audit",Long.class)).isEqualTo(1);
        }finally{start.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
}
