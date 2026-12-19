package thesis.webplatform;

import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.sync.CatalogFreezeService;
import thesis.webplatform.catalog.sync.CatalogOperatorTransactions;
import static org.assertj.core.api.Assertions.*;

/** Add rollback-only generations beside the retained M1 snapshot. No cleanup/reset or active mutation. */
@SpringBootTest @ActiveProfiles("db-test")
class CatalogM2PreservedIT {
    @Autowired JdbcTemplate jdbc; @Autowired CatalogFreezeService freezer; @Autowired ObjectMapper json;
    @Autowired CatalogOperatorTransactions operators;
    @Test @Transactional void publishedReadbackRejectsStaleObservationWithoutAnyMutation(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        var before=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");
        var observed=operators.observePublished();operators.validatePublished(observed);
        assertThat(observed.generation().version()).isEqualTo("03122b48-d778-4b52-bb51-e8b724cd0dc7");
        assertThatThrownBy(()->operators.validatePublished(new CatalogOperatorTransactions.Published(observed.revision()+1,observed.generation()))).hasMessage("SYNC_OPERATOR_STALE_OBSERVATION");
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(before);
    }
    @Test @Transactional void historicalFreezeKeepsOriginalPriceFxAndPublishedBaseline(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        var before=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");
        long active=((Number)before.get("active_generation_id")).longValue();
        var original=jdbc.queryForMap("SELECT gp.*,r.attributes FROM generation_products gp JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=? ORDER BY gp.product_id LIMIT 1",active);
        String version=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,fx_snapshot_id,state,product_count,schema_version,created_at) SELECT ?,id,fx_snapshot_id,'STAGED',1,schema_version,UTC_TIMESTAMP(6) FROM catalog_generations WHERE id=?",version,active);
        long fixture=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);
        jdbc.update("INSERT INTO generation_categories(generation_id,category_id) SELECT ?,category_id FROM generation_categories WHERE generation_id=?",fixture,active);
        jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable) VALUES(?,?,?,?,?,?)",fixture,original.get("product_id"),original.get("revision_id"),original.get("effective_price_vnd"),original.get("fx_snapshot_id"),original.get("sellable"));
        String futureFx=UUID.randomUUID().toString(),fixtureHash=UUID.randomUUID().toString().replace("-","").repeat(2);
        jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) SELECT ?,provider,base,quote,rate,DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 1 DAY),DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 1 DAY),?,'VALIDATED' FROM fx_snapshots WHERE id=?",futureFx,fixtureHash,original.get("fx_snapshot_id"));
        long future=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,futureFx);
        jdbc.update("UPDATE catalog_generations SET fx_snapshot_id=? WHERE id=?",future,fixture);
        assertThatThrownBy(()->freezer.freeze(version)).hasMessage("SYNC_FX_UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_manifests WHERE generation_id=?",Long.class,fixture)).isZero();
        jdbc.update("UPDATE catalog_generations SET fx_snapshot_id=? WHERE id=?",original.get("fx_snapshot_id"),fixture);
        var receipt=freezer.freeze(version);assertThat(receipt.productCount()).isEqualTo(1);
        var wire=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_chunks WHERE generation_id=? AND number=0",byte[].class,fixture)).path("products").get(0);
        assertThat(new BigDecimal(wire.path("effective_price_vnd").toString())).isEqualByComparingTo((BigDecimal)original.get("effective_price_vnd"));
        assertThat(wire.path("attributes")).isEqualTo(json.readTree((String)original.get("attributes")));
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(before);
        assertThat(freezer.freeze(version).manifestSha256()).isEqualTo(receipt.manifestSha256());
    }
    @Test @Transactional void newManualRevisionProjectsOnlyItsOwnGenerationAndLeavesPublishedRawUntouched(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        var before=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");
        long active=((Number)before.get("active_generation_id")).longValue();
        var original=jdbc.queryForMap("SELECT gp.*,r.attributes,r.revision_no FROM generation_products gp JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=? ORDER BY gp.product_id LIMIT 1",active);
        String account=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'M2 rollback fixture','synthetic-only','ADMIN',FALSE,FALSE,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",account,account+"@example.invalid",account+"@example.invalid");
        long actor=jdbc.queryForObject("SELECT id FROM accounts WHERE public_id=?",Long.class,account);
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,description,attributes,source_price_usd,pricing_mode,fixed_price_vnd,actor_id,created_at) SELECT product_id,revision_no+1,category_id,title,description,attributes,source_price_usd,pricing_mode,fixed_price_vnd,?,UTC_TIMESTAMP(6) FROM product_revisions WHERE id=?",actor,original.get("revision_id"));
        long manual=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=? AND revision_no=?",Long.class,original.get("product_id"),((Number)original.get("revision_no")).longValue()+1);
        String version=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,fx_snapshot_id,state,product_count,schema_version,created_at) SELECT ?,id,fx_snapshot_id,'STAGED',1,schema_version,UTC_TIMESTAMP(6) FROM catalog_generations WHERE id=?",version,active);
        long fixture=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);
        jdbc.update("INSERT INTO generation_categories(generation_id,category_id) SELECT ?,category_id FROM generation_categories WHERE generation_id=?",fixture,active);
        jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable) VALUES(?,?,?,?,?,?)",fixture,original.get("product_id"),manual,original.get("effective_price_vnd"),original.get("fx_snapshot_id"),original.get("sellable"));
        freezer.freeze(version);
        var projected=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_chunks WHERE generation_id=? AND number=0",byte[].class,fixture)).path("products").get(0).path("attributes");
        assertThat(projected.path("embedding_text").asString()).startsWith("title: ");
        assertThat(projected.path("color").isNull()).isTrue();assertThat(projected.path("size_dim1_cm").isNull()).isTrue();
        assertThat(projected.path("category_path")).isEqualTo(json.readTree((String)original.get("attributes")).path("category_path"));
        assertThat(jdbc.queryForObject("SELECT attributes FROM product_revisions WHERE id=?",String.class,manual)).isEqualTo(original.get("attributes"));
        assertThat(jdbc.queryForObject("SELECT attributes FROM product_revisions WHERE id=?",String.class,original.get("revision_id"))).isEqualTo(original.get("attributes"));
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(before);
    }
}
