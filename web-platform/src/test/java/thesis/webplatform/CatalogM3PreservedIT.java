package thesis.webplatform;

import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.*;
import thesis.webplatform.catalog.admin.*;
import thesis.webplatform.media.*;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Rollback-only fixtures beside the retained M1 snapshot; no importer, reset or cleanup. */
@SpringBootTest @ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
@Transactional
class CatalogM3PreservedIT {
    @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper json; @Autowired MockMvc mvc;
    @Autowired CatalogAdminCategoryService categories; @Autowired CatalogAdminProductService products;
    @Autowired CatalogAdminStockService stock; @Autowired CatalogReadService publicCatalog;
    @Autowired CatalogAdminReadService adminCatalog; @Autowired AccountRepository accounts;
    @Autowired MediaMetadataService media; @Autowired PlatformTransactionManager transactions;
    Map<String,Object> baseline;
    @BeforeEach void guard(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        baseline=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");
        assertThat(baseline.get("state")).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isGreaterThanOrEqualTo(15714);
    }
    private AccountPrincipal actor(String role){
        String id=UUID.randomUUID().toString(),email=id+"@example.invalid";
        jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,email_verified_at,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'M3 synthetic rollback','not-a-login-password',?,UTC_TIMESTAMP(6),FALSE,FALSE,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,email,email,role);
        return new AccountPrincipal(accounts.findByEmailLogin(email).orElseThrow());
    }
    private CatalogAdminCategoryService.Created category(AccountPrincipal actor){
        return categories.create(actor,new CatalogAdminCategoryService.Input(UUID.randomUUID().toString(),"M3 rollback "+UUID.randomUUID(),null),UUID.randomUUID().toString());
    }
    private ObjectNode input(String category){
        return json.createObjectNode().put("operation_key",UUID.randomUUID().toString()).put("title","M3 raw <script> fixture")
            .put("category_id",category).put("pricing_mode","FIXED_VND").put("fixed_price_vnd","25000").put("initial_stock",3);
    }
    private List<Long> counts(){
        return List.of("products","product_revisions","catalog_sync_jobs","catalog_generations","catalog_admin_audit","client_operations","stock_movements","categories")
            .stream().map(table->jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class)).toList();
    }
    @Test void createReplayEditStaleAndNoopKeepImmutableHistoryAndFifo(){
        var actor=actor("ADMIN");var cat=category(actor);var body=input(cat.category_id());
        body.putObject("attributes").put("color_raw","Màu demo chưa chuẩn hóa").putNull("material");
        var created=products.create(actor,body,UUID.randomUUID().toString());var before=counts();
        assertThat(UUID.fromString(created.product_id()).version()).isEqualTo(4);
        assertThat(products.create(actor,body,UUID.randomUUID().toString())).isEqualTo(created);
        assertThat(counts()).isEqualTo(before);
        var different=body.deepCopy().put("title","Changed payload");
        assertThatThrownBy(()->products.create(actor,different,UUID.randomUUID().toString())).isInstanceOf(CatalogRequestException.class);
        var edit=json.createObjectNode().put("expected_revision",1).put("fixed_price_vnd","26000");
        var changed=products.edit(actor,created.product_id(),edit,UUID.randomUUID().toString());
        assertThat(changed.revision()).isEqualTo("2");before=counts();
        var noop=products.edit(actor,created.product_id(),json.createObjectNode().put("expected_revision",2),UUID.randomUUID().toString());
        assertThat(noop.state()).isEqualTo("UNCHANGED");assertThat(counts()).isEqualTo(before);
        assertThatThrownBy(()->products.edit(actor,created.product_id(),json.createObjectNode().put("expected_revision",1).put("fixed_price_vnd","26000"),UUID.randomUUID().toString()))
            .isInstanceOfSatisfying(CatalogRequestException.class,e->{assertThat(e.status()).isEqualTo(409);assertThat(e.code()).isEqualTo("PRODUCT_REVISION_CONFLICT");});
        assertThat(counts()).isEqualTo(before);
        var prices=jdbc.queryForList("SELECT CAST(r.fixed_price_vnd AS CHAR) FROM product_revisions r JOIN products p ON p.id=r.product_id WHERE p.product_id=? ORDER BY r.revision_no",String.class,created.product_id());
        assertThat(prices).containsExactly("25000","26000");
        assertThat(adminCatalog.detail(actor,created.product_id()).attributes().path("color").isNull()).isTrue();
        assertThat(adminCatalog.detail(actor,created.product_id()).attributes().path("color_raw").asString()).isEqualTo("Màu demo chưa chuẩn hóa");
        assertThat(jdbc.queryForObject("SELECT p.public_id FROM catalog_generations g JOIN catalog_generations p ON p.id=g.parent_id WHERE g.public_id=?",String.class,changed.generation_id())).isEqualTo(created.generation_id());
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(baseline);
        assertThatThrownBy(()->publicCatalog.detail(created.product_id())).isInstanceOf(CatalogRequestException.class);
    }
    @Test void authorizationCsrfAndStrictPayloadFailBeforeAnyEffects() throws Exception {
        var admin=actor("ADMIN");var member=actor("MEMBER");var cat=category(admin);var body=input(cat.category_id());var before=counts();
        mvc.perform(post("/api/admin/products").with(user(admin)).contentType("application/json").content(body.toString())).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/products").with(user(member)).with(csrf()).contentType("application/json").content(body.toString())).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/products").with(csrf()).contentType("application/json").content(body.toString())).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/products").with(user(admin)).with(csrf()).contentType("application/json").content(body.deepCopy().put("product_id","client-id").toString())).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/admin/products").with(user(admin)).with(csrf()).contentType("application/json").content(body.toString()+"{}" )).andExpect(status().isUnprocessableEntity());
        jdbc.update("UPDATE accounts SET locked=TRUE,security_revision=security_revision+1 WHERE id=?",admin.id());
        assertThatThrownBy(()->products.create(admin,body,UUID.randomUUID().toString())).isInstanceOf(CatalogRequestException.class);
        assertThat(counts()).isEqualTo(before);
    }
    @Test void unchangedHtmlSaveReportsUnchangedInsteadOfClaimingNewPendingContent() throws Exception {
        var actor=actor("ADMIN");var cat=category(actor);var created=products.create(actor,input(cat.category_id()),UUID.randomUUID().toString());var before=counts();
        mvc.perform(post("/admin/products/"+created.product_id()+"/edit").with(user(actor)).with(csrf())
            .param("expected_revision","1").param("title","M3 raw <script> fixture").param("category_id",cat.category_id())
            .param("pricing_mode","FIXED_VND").param("fixed_price_vnd","25000"))
            .andExpect(status().is3xxRedirection()).andExpect(flash().attribute("productUnchanged",true)).andExpect(flash().attributeCount(1));
        assertThat(counts()).isEqualTo(before);
    }
    @Test void stockReservedStaleNoopAndDisableKeepAtomicEffects(){
        var actor=actor("ADMIN");var created=products.create(actor,input(category(actor).category_id()),UUID.randomUUID().toString());
        jdbc.update("UPDATE inventory SET reserved=2 WHERE product_id=(SELECT id FROM products WHERE product_id=?)",created.product_id());
        var before=counts();
        assertThatThrownBy(()->stock.adjust(actor,created.product_id(),new CatalogAdminStockService.Input(1,0,"Synthetic only"),UUID.randomUUID().toString())).isInstanceOf(CatalogRequestException.class);
        stock.adjust(actor,created.product_id(),new CatalogAdminStockService.Input(3,0,"Synthetic noop"),UUID.randomUUID().toString());assertThat(counts()).isEqualTo(before);
        var updated=stock.adjust(actor,created.product_id(),new CatalogAdminStockService.Input(4,0,"Synthetic adjustment"),UUID.randomUUID().toString());
        assertThat(updated.on_hand()).isEqualTo("4");assertThat(updated.reserved()).isEqualTo("2");assertThat(updated.stock_version()).isEqualTo("1");
        assertThat(counts().get(2)).isEqualTo(before.get(2));before=counts();
        assertThatThrownBy(()->stock.adjust(actor,created.product_id(),new CatalogAdminStockService.Input(4,0,"Stale noop"),UUID.randomUUID().toString())).isInstanceOf(CatalogRequestException.class);assertThat(counts()).isEqualTo(before);
        var disabled=products.disable(actor,created.product_id(),json.createObjectNode().put("expected_revision",1),UUID.randomUUID().toString());assertThat(disabled.disabled()).isTrue();
        before=counts();assertThat(products.disable(actor,created.product_id(),json.createObjectNode().put("expected_revision",1),UUID.randomUUID().toString()).state()).isEqualTo("UNCHANGED");assertThat(counts()).isEqualTo(before);
        assertThat(adminCatalog.detail(actor,created.product_id()).product().on_hand()).isEqualTo("4");
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(baseline);
    }
    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void auditFailureRollsBackAllNewRowsWithoutTouchingRetainedSnapshot(){
        var before=counts();long accountsBefore=jdbc.queryForObject("SELECT COUNT(*) FROM accounts",Long.class);
        var transaction=new TransactionTemplate(transactions);
        assertThatThrownBy(()->transaction.execute(status->{
            var actor=actor("ADMIN");var cat=category(actor);String request=UUID.randomUUID().toString();
            products.create(actor,input(cat.category_id()),request);
            products.create(actor,input(cat.category_id()),request);return null;
        })).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(counts()).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts",Long.class)).isEqualTo(accountsBefore);
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(baseline);
    }
    @Test void publicRawColorRenderAndSharedMediaReferencesUseActiveRevisionOnly() throws Exception {
        var actor=actor("ADMIN");var cat=category(actor);var firstBody=input(cat.category_id());
        firstBody.putObject("attributes").put("color_raw","Màu demo <b>raw</b>").putNull("material");
        var first=products.create(actor,firstBody,UUID.randomUUID().toString());
        var second=products.create(actor,input(cat.category_id()).put("title","M3 shared reference"),UUID.randomUUID().toString());
        String asset=UUID.randomUUID().toString();
        // Metadata/reference fixture only: bytes and real publication are verified separately in M3 runtime.
        media.save(actor,new MediaStorage.Stored(asset,asset+".png","image/png",8,"a".repeat(64)));
        long assetId=jdbc.queryForObject("SELECT id FROM media_assets WHERE public_id=?",Long.class,asset);
        for(var p:List.of(first,second))jdbc.update("INSERT INTO product_media(revision_id,asset_id,position) SELECT desired_revision_id,?,0 FROM products WHERE product_id=?",assetId,p.product_id());
        assertThatThrownBy(()->media.lookup(asset,null,false)).isInstanceOf(MediaException.class);
        long generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,second.generation_id());
        jdbc.update("UPDATE catalog_generations SET state='ACTIVE',manifest_hash=?,proof_json='{}' WHERE id=?","b".repeat(64),generation);
        jdbc.update("UPDATE publication_control SET active_generation_id=? WHERE id=1",generation);
        jdbc.update("UPDATE categories SET state='ACTIVE' WHERE public_id=?",cat.category_id());jdbc.update("UPDATE media_assets SET state='AVAILABLE' WHERE id=?",assetId);
        assertThat(media.lookup(asset,null,false).assetId()).isEqualTo(asset);
        assertThatThrownBy(()->media.lookup(asset,null,true)).isInstanceOfSatisfying(MediaException.class,e->assertThat(e.status()).isEqualTo(401));
        var card=publicCatalog.detail(first.product_id());assertThat(card.attributes().get("color")).isNull();assertThat(card.attributes().get("color_raw")).isEqualTo("Màu demo <b>raw</b>");assertThat(card.image_url()).isEqualTo("/media/"+asset);
        mvc.perform(get("/products/"+first.product_id())).andExpect(status().isOk()).andExpect(content().string(containsString("Màu ghi trên sản phẩm"))).andExpect(content().string(containsString("Màu demo &lt;b&gt;raw&lt;/b&gt;")));
        products.disable(actor,first.product_id(),json.createObjectNode().put("expected_revision",1),UUID.randomUUID().toString());
        assertThat(publicCatalog.snapshotForTurn(generation,second.generation_id(),first.product_id()).validationState()).isEqualTo("DISABLED");
        assertThatThrownBy(()->publicCatalog.detail(first.product_id())).isInstanceOf(CatalogRequestException.class);
        assertThat(media.lookup(asset,null,false).assetId()).isEqualTo(asset);
        products.disable(actor,second.product_id(),json.createObjectNode().put("expected_revision",1),UUID.randomUUID().toString());
        assertThatThrownBy(()->media.lookup(asset,null,false)).isInstanceOfSatisfying(MediaException.class,e->assertThat(e.status()).isEqualTo(404));
        assertThat(media.lookup(asset,actor,true).assetId()).isEqualTo(asset);
    }
}
