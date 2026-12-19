package thesis.webplatform;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.*;
import thesis.webplatform.catalog.CatalogSourceReader.*;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static thesis.webplatform.catalog.CatalogSourceReaderTest.*;

@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class CatalogFoundationIT {
    @Autowired CatalogSourceReader source;
    @Autowired CatalogImportService importer;
    @Autowired CatalogReadService catalog;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @TempDir Path directory;
    @BeforeEach void onlyConfirmedIsolatedTestDb() { assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test"); }
    @Test @Transactional void importsAllSourceFieldsStagedAndRerunPreservesStockAndDesiredRevision() throws Exception {
        var snapshot=fixture(2); var receipt=importer.importSnapshot(snapshot,10);
        assertThat(receipt.outcome()).isEqualTo("CREATED_STAGED");
        long generation=generation(receipt); long product=product(snapshot.products().get(0).productId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_products WHERE generation_id=?",Integer.class,generation)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT on_hand FROM inventory WHERE product_id=?",Long.class,product)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT manifest_hash FROM catalog_generations WHERE id=?",String.class,generation)).isNull();
        assertThat(catalog.list(filter()).items()).isEmpty();
        jdbc.update("UPDATE inventory SET on_hand=7,reserved=1,stock_version=1 WHERE product_id=?",product);
        long revised=revision2(product,"Pending change");
        jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",revised,product);
        var repeated=importer.importSnapshot(snapshot,10);
        assertThat(repeated.generationId()).isEqualTo(receipt.generationId()); assertThat(repeated.outcome()).isEqualTo("REUSED_WITHOUT_RESET");
        assertThat(jdbc.queryForObject("SELECT on_hand-reserved FROM inventory WHERE product_id=?",Long.class,product)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT desired_revision_id FROM products WHERE id=?",Long.class,product)).isEqualTo(revised);
        var attributes=jdbc.queryForObject("SELECT attributes FROM product_revisions WHERE product_id=? AND revision_no=1",String.class,product);
        assertThat(json.readTree(attributes).get("details_json").asString()).isEqualTo("{\"source\":\"fixture\"}");
        assertThat(json.readTree(attributes).get("brand").isNull()).isTrue();
    }
    @Test @Transactional void activeReadsUsePublishedRevisionExactFiltersCasePagingAndSafeDtos() throws Exception {
        var snapshot=fixture(3); var receipt=importer.importSnapshot(snapshot,10); long generation=generation(receipt);
        activateOnlySyntheticFixture(generation);
        String first=snapshot.products().get(0).productId(); long product=product(first);
        long pending=revision2(product,"SECRET_PENDING"); jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",pending,product);
        var result=catalog.list(filter()); assertThat(result.items()).hasSize(3); assertThat(result.total()).isEqualTo(3);
        assertThat(result.items().get(0).title()).contains("<script>").doesNotContain("SECRET_PENDING");
        assertThat(result.items().get(0).effective_price_vnd()).isEqualTo("1000");
        assertThat(result.items().get(0).attributes().get("brand")).isNull();
        String category=result.items().get(0).category_id();
        assertThat(catalog.list(new CatalogReadService.Filter("%",category,null,null,0,20)).items()).hasSize(1);
        assertThat(catalog.list(new CatalogReadService.Filter("",category,new BigDecimal("1001"),new BigDecimal("1002"),0,1)).total()).isEqualTo(2);
        assertThat(catalog.list(new CatalogReadService.Filter("",category,null,null,1,2)).items()).hasSize(1);
        assertThatThrownBy(()->catalog.detail(first.toLowerCase(Locale.ROOT))).isInstanceOf(CatalogRequestException.class);
        mvc.perform(get("/api/products")).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(3))
                .andExpect(jsonPath("$.data.items[0].effective_price_vnd").value("1000"))
                .andExpect(jsonPath("$.data.items[0].source_artifact_hash").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].actor_id").doesNotExist()).andExpect(jsonPath("$.request_id").isString());
        mvc.perform(get("/products").param("size","1")).andExpect(status().isOk()).andExpect(content().string(containsString("&lt;script&gt;")))
                .andExpect(content().string(containsString("Trang sau"))).andExpect(content().string(org.hamcrest.Matchers.not(containsString("SECRET_PENDING"))));
        mvc.perform(get("/products/"+first)).andExpect(status().isOk()).andExpect(content().string(containsString("Chưa có thông tin")));
    }
    @Test @Transactional void hidesPendingDisabledAndInvalidPointerButSwitchingCanStillBrowseOldCatalog() throws Exception {
        var snapshot=fixture(1); var receipt=importer.importSnapshot(snapshot,10); long generation=generation(receipt);
        String id=snapshot.products().get(0).productId(); long product=product(id);
        mvc.perform(get("/api/products")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("CATALOG_NOT_READY"));
        mvc.perform(get("/api/products/"+id)).andExpect(status().isNotFound());
        activateOnlySyntheticFixture(generation);
        jdbc.update("UPDATE categories SET state='PENDING' WHERE id=(SELECT category_id FROM product_revisions WHERE product_id=? AND revision_no=1)",product);
        assertThat(catalog.list(filter()).items()).isEmpty();
        jdbc.update("UPDATE categories SET state='ACTIVE' WHERE id=(SELECT category_id FROM product_revisions WHERE product_id=? AND revision_no=1)",product);
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",product);
        mvc.perform(get("/api/products/"+id)).andExpect(status().isNotFound());
        jdbc.update("UPDATE products SET immediate_disabled=FALSE WHERE id=?",product);
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES (?,?,'SWITCHING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",UUID.randomUUID().toString(),generation);
        long job=jdbc.queryForObject("SELECT id FROM catalog_sync_jobs WHERE generation_id=?",Long.class,generation);
        jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=? WHERE id=1",job);
        assertThat(catalog.list(filter()).items()).hasSize(1);
        jdbc.update("UPDATE catalog_generations SET state='FAILED' WHERE id=?",generation);
        mvc.perform(get("/api/products")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("CATALOG_UNAVAILABLE"));
    }
    @Test @Transactional void constraintsProtectRevisionOwnershipInventoryAndPublicationProof() throws Exception {
        var receipt=importer.importSnapshot(fixture(2),10); long generation=generation(receipt);
        var ids=jdbc.queryForList("SELECT product_id FROM generation_products WHERE generation_id=? ORDER BY product_id",Long.class,generation);
        long otherRevision=jdbc.queryForObject("SELECT desired_revision_id FROM products WHERE id=?",Long.class,ids.get(1));
        assertThatThrownBy(()->jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",otherRevision,ids.get(0))).isInstanceOf(DataAccessException.class).satisfies(e->sqlError(e,1216));
        assertThatThrownBy(()->jdbc.update("UPDATE inventory SET reserved=11 WHERE product_id=?",ids.get(0))).isInstanceOf(DataAccessException.class).satisfies(e->sqlError(e,3819));
        assertThatThrownBy(()->jdbc.update("UPDATE catalog_generations SET state='ACTIVE' WHERE id=?",generation)).isInstanceOf(DataAccessException.class).satisfies(e->sqlError(e,3819));
    }
    @Test @Transactional void collisionAndDifferentReceiptPolicyNeverOverwriteExistingProducts() throws Exception {
        var snapshot=fixture(1); importer.importSnapshot(snapshot,10);
        var other=new Snapshot("a".repeat(64),"different.csv",snapshot.products());
        assertThatThrownBy(()->importer.importSnapshot(other,10)).hasMessageContaining("PRODUCT_ID_COLLISION");
        assertThatThrownBy(()->importer.importSnapshot(snapshot,11)).hasMessageContaining("RECEIPT_POLICY_MISMATCH");
        assertThat(jdbc.queryForObject("SELECT on_hand FROM inventory WHERE product_id=?",Long.class,product(snapshot.products().get(0).productId()))).isEqualTo(10);
    }
    @Test void failureAfterInsertsRollsBackEntireImportIncludingCategoriesAndReceipt() throws Exception {
        var snapshot=fixture(1); var p=snapshot.products().get(0);
        var invalid=new Product(p.productId(),p.title(),p.description(),p.categoryPath(),BigDecimal.valueOf(-1),p.imageUrl(),p.attributesJson(),p.sourceLocator());
        var bad=new Snapshot(snapshot.sha256(),snapshot.artifactName(),List.of(invalid));
        long products=jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class),categories=jdbc.queryForObject("SELECT COUNT(*) FROM categories",Long.class);
        assertThatThrownBy(()->importer.importSnapshot(bad,10)).hasMessageContaining("DATABASE_INSERT_REJECTED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isEqualTo(products);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM categories",Long.class)).isEqualTo(categories);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_imports WHERE artifact_sha256=?",Long.class,snapshot.sha256())).isZero();
    }
    @Test @Transactional void inputErrorsAndSecurityReturnSafeApiEnvelopesAndHtmlStates() throws Exception {
        mvc.perform(get("/products")).andExpect(status().isOk()).andExpect(content().string(containsString("Danh mục đang được chuẩn bị")));
        mvc.perform(get("/api/products").param("size","101")).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("INVALID_FILTER"));
        mvc.perform(get("/api/products").param("page","abc")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.request_id").isString());
        mvc.perform(get("/api/admin/products")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
        mvc.perform(post("/api/products")).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ACCESS_DENIED"));
        mvc.perform(post("/api/products").with(csrf())).andExpect(status().isUnauthorized());
    }
    @Test @Transactional void derivedPriceRequiresValidFxAndUsesSourceTimeForExact72HourBoundary() throws Exception {
        var snapshot=fixture(1); var receipt=importer.importSnapshot(snapshot,10); long generation=generation(receipt);
        activateOnlySyntheticFixture(generation); long product=product(snapshot.products().get(0).productId());
        jdbc.update("UPDATE product_revisions SET pricing_mode='USD_DERIVED',fixed_price_vnd=NULL WHERE product_id=?",product);
        assertThat(catalog.detail(snapshot.products().get(0).productId()).effective_price_vnd()).isNull();
        LocalDateTime updated=LocalDateTime.of(2026,10,8,10,0); String fx=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) VALUES (?,'TEST_ONLY','USD','VND',25000,?,? ,?,'VALIDATED')",fx,updated,updated.plusDays(2),"e".repeat(64));
        long fxId=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,fx);
        jdbc.update("UPDATE generation_products SET fx_snapshot_id=? WHERE generation_id=?",fxId,generation);
        var boundary=new CatalogReadService(jdbc,json,Clock.fixed(updated.toInstant(ZoneOffset.UTC).plus(Duration.ofHours(72)),ZoneOffset.UTC));
        var card=boundary.detail(snapshot.products().get(0).productId());
        assertThat(card.availability()).isEqualTo("AVAILABLE"); assertThat(card.warning()).isNotNull(); assertThat(card.fx_snapshot_id()).isEqualTo(fx);
        var expired=new CatalogReadService(jdbc,json,Clock.fixed(updated.toInstant(ZoneOffset.UTC).plus(Duration.ofHours(72)).plusSeconds(1),ZoneOffset.UTC));
        assertThat(expired.detail(snapshot.products().get(0).productId()).availability()).isEqualTo("PRICE_UNAVAILABLE");
        jdbc.update("UPDATE fx_snapshots SET state='REJECTED' WHERE id=?",fxId);
        assertThat(boundary.detail(snapshot.products().get(0).productId()).effective_price_vnd()).isNull();
    }
    @Test void twoConcurrentImportsCommitOneReceiptAndOneInventoryWithoutReset() throws Exception {
        var snapshot=fixture(2); var start=new CountDownLatch(1); var pool=Executors.newFixedThreadPool(2);
        try {
            Callable<CatalogImportService.Receipt> operation=()->{ start.await(10,TimeUnit.SECONDS); return importer.importSnapshot(snapshot,10); };
            var first=pool.submit(operation); var second=pool.submit(operation); start.countDown();
            var results=List.of(first.get(20,TimeUnit.SECONDS),second.get(20,TimeUnit.SECONDS));
            assertThat(results.stream().map(CatalogImportService.Receipt::outcome)).containsExactlyInAnyOrder("CREATED_STAGED","REUSED_WITHOUT_RESET");
            assertThat(results.get(0).generationId()).isEqualTo(results.get(1).generationId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_imports WHERE artifact_sha256=?",Long.class,snapshot.sha256())).isEqualTo(1);
        } finally {
            pool.shutdownNow(); assertThat(pool.awaitTermination(20,TimeUnit.SECONDS)).isTrue();
            // Delete only this test's committed synthetic fixture, in FK order; never truncate shared tables.
            var receipts=jdbc.queryForList("SELECT generation_id FROM catalog_imports WHERE artifact_sha256=?",Long.class,snapshot.sha256());
            for (long generation:receipts) {
                var productIds=jdbc.queryForList("SELECT product_id FROM generation_products WHERE generation_id=?",Long.class,generation);
                jdbc.update("DELETE FROM catalog_imports WHERE artifact_sha256=?",snapshot.sha256());
                jdbc.update("DELETE FROM generation_products WHERE generation_id=?",generation);
                jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",generation);
                jdbc.update("DELETE FROM catalog_generations WHERE id=? AND state='STAGED'",generation);
                for (long id:productIds) {
                    jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",id);
                    jdbc.update("DELETE FROM product_media WHERE revision_id IN (SELECT id FROM product_revisions WHERE product_id=?)",id);
                    jdbc.update("DELETE FROM product_revisions WHERE product_id=?",id);
                    jdbc.update("DELETE FROM inventory WHERE product_id=?",id);
                    jdbc.update("DELETE FROM products WHERE id=?",id);
                }
            }
            String path=snapshot.products().get(0).categoryPath();
            jdbc.update("DELETE FROM categories WHERE normalized_path=?",path);
            jdbc.update("DELETE FROM categories WHERE normalized_path=?",path.substring(0,path.lastIndexOf(" > ")));
        }
    }
    private Snapshot fixture(int count) throws Exception {
        String nonce=UUID.randomUUID().toString(); var rows=new ArrayList<Map<String,String>>();
        for (int n=0;n<count;n++) {
            var row=row("TEST_"+nonce+"_"+n); row.put("category_path","TEST_"+nonce+" > Kitchen");
            row.put("title",n==0 ? "<script>Test% 🍚</script>" : "Test product "+n); row.put("details_json","{\"source\":\"fixture\"}"); rows.add(row);
        }
        Path file=directory.resolve("synthetic.csv"); Files.writeString(file,csv(rows,CatalogSourceReader.HEADERS));
        return source.read(file,CatalogSourceReader.sha256(Files.readAllBytes(file)));
    }
    private long generation(CatalogImportService.Receipt receipt) { return jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,receipt.generationId()); }
    private long product(String productId) { return jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,productId); }
    private long revision2(long product,String title) {
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,attributes,pricing_mode,fixed_price_vnd,created_at) SELECT product_id,2,category_id,?,attributes,'FIXED_VND',5000,UTC_TIMESTAMP(6) FROM product_revisions WHERE product_id=? AND revision_no=1",title,product);
        return jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=? AND revision_no=2",Long.class,product);
    }
    private void activateOnlySyntheticFixture(long generation) {
        // Test DB only: this tests public queries; it is NOT an AI publisher/integration proof.
        jdbc.update("UPDATE product_revisions SET pricing_mode='FIXED_VND',fixed_price_vnd=1000 WHERE id IN (SELECT revision_id FROM generation_products WHERE generation_id=?)",generation);
        jdbc.update("UPDATE categories SET state='ACTIVE' WHERE id IN (SELECT category_id FROM product_revisions WHERE id IN (SELECT revision_id FROM generation_products WHERE generation_id=?))",generation);
        jdbc.update("UPDATE generation_products SET effective_price_vnd=1000+(product_id-(SELECT MIN(product_id) FROM (SELECT product_id FROM generation_products WHERE generation_id=?) scoped)),sellable=TRUE WHERE generation_id=?",generation,generation);
        jdbc.update("UPDATE catalog_generations SET state='ACTIVE',manifest_hash=?,proof_json='{\"test_only\":true}' WHERE id=?","f".repeat(64),generation);
        jdbc.update("UPDATE publication_control SET active_generation_id=?,state='AVAILABLE' WHERE id=1",generation);
    }
    private CatalogReadService.Filter filter() { return new CatalogReadService.Filter("",null,null,null,0,20); }
    private static void sqlError(Throwable e,int code) {
        var cause=((DataAccessException)e).getMostSpecificCause();
        assertThat(cause).isInstanceOf(java.sql.SQLException.class);
        assertThat(((java.sql.SQLException)cause).getErrorCode()).isEqualTo(code);
    }
}
