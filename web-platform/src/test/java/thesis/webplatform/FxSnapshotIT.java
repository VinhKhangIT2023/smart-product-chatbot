package thesis.webplatform;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import thesis.webplatform.catalog.*;
import thesis.webplatform.pricing.*;
import static org.assertj.core.api.Assertions.*;
import static thesis.webplatform.catalog.CatalogSourceReaderTest.*;

@SpringBootTest
@ActiveProfiles("db-test")
class FxSnapshotIT {
    @Autowired FxSnapshotService fx;
    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired CatalogSourceReader reader;
    @Autowired CatalogImportService importer;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ApplicationContext context;
    @TempDir Path directory;
    @TestConfiguration static class Configuration {
        @Bean @Primary MutableClock testFxClock(){return new MutableClock();}
    }
    static class MutableClock extends Clock {
        volatile Instant current;
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return current;}
        void advance(long seconds){current=current.plusSeconds(seconds);}
    }
    @BeforeEach void isolatedFixture(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        clock.current=Instant.parse("2026-10-09T00:00:00Z");
        assertThat(context.getBeansOfType(FxWorker.class)).isEmpty();
        if(TransactionSynchronizationManager.isActualTransactionActive())due();
    }
    private void due(){jdbc.update("UPDATE fx_fetch_control SET next_attempt_at=? WHERE id=1",utc(clock.instant()));}
    private FxResponseParser.Fetched fetched(){
        return new FxResponseParser.Fetched(new BigDecimal("100.000000000000"),clock.instant().minusSeconds(3600),clock.instant().plusSeconds(82800),clock.instant(),0,UUID.randomUUID().toString().replace("-","").repeat(2));
    }
    private long lastSnapshot(){return jdbc.queryForObject("SELECT last_snapshot_id FROM fx_fetch_control WHERE id=1",Long.class);}
    private long generation(FxSnapshotService.StageReceipt receipt){return jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,receipt.generationId());}
    private long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    @Test @Transactional void fxReuseRequiresSameTaxonomyMembership() throws Exception {
        var row=row("FX_TAXONOMY");Path path=directory.resolve("taxonomy.csv");Files.writeString(path,csv(List.of(row),CatalogSourceReader.HEADERS));importer.importSnapshot(reader.read(path,CatalogSourceReader.sha256(Files.readAllBytes(path))),10);
        assertThat(fx.accept(fx.claimDue().orElseThrow(),fetched())).isTrue();var first=fx.stageLatest().orElseThrow();long old=generation(first);
        String name="Later category",category=UUID.randomUUID().toString();jdbc.update("INSERT INTO categories(public_id,name,normalized_path,path_hash,state,source,created_at,updated_at) VALUES(?,?,?,?,'PENDING','ADMIN',?,?)",category,name,name,CatalogSourceReader.sha256(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)),utc(clock.instant()),utc(clock.instant()));
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=TRUE WHERE id=1");var next=fx.stageLatest().orElseThrow();assertThat(next.generationId()).isNotEqualTo(first.generationId());assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,old)).isEqualTo(2);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,generation(next))).isEqualTo(3);
    }
    private static LocalDateTime utc(Instant instant){return LocalDateTime.ofInstant(instant,ZoneOffset.UTC);}

    @Test void concurrentClaimsHaveOneDurableOwnerAndDoNotRunProvider() throws Exception {
        var before=jdbc.queryForMap("SELECT state,revision,next_attempt_at,last_attempt_at,last_snapshot_id FROM fx_fetch_control WHERE id=1");
        assertThat(before.get("state")).isEqualTo("IDLE");assertThat(before.get("last_snapshot_id")).isNull();
        due();var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);var owner=new AtomicReference<String>();
        try{
            Callable<Optional<FxSnapshotService.Claim>> operation=()->{start.await(10,TimeUnit.SECONDS);var claim=fx.claimDue();claim.ifPresent(c->owner.set(c.owner()));return claim;};
            var first=pool.submit(operation);var second=pool.submit(operation);start.countDown();
            var claims=List.of(first.get(20,TimeUnit.SECONDS),second.get(20,TimeUnit.SECONDS));
            assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT lease_owner FROM fx_fetch_control WHERE id=1",String.class)).isEqualTo(owner.get());
            assertThat(count("fx_snapshots")).isZero();
        }finally{
            pool.shutdownNow();assertThat(pool.awaitTermination(20,TimeUnit.SECONDS)).isTrue();
            // Restore only this fixture's owned singleton lease in the confirmed test DB.
            if(owner.get()!=null)assertThat(jdbc.update("UPDATE fx_fetch_control SET state='IDLE',revision=?,lease_owner=NULL,lease_until=NULL,next_attempt_at=?,last_attempt_at=? WHERE id=1 AND lease_owner=?",before.get("revision"),before.get("next_attempt_at"),before.get("last_attempt_at"),owner.get())).isEqualTo(1);
        }
    }
    @Test @Transactional void expiredLeaseCanBeReclaimedAndLateWriterCannotCommitOrFailNewClaim(){
        var old=fx.claimDue().orElseThrow();assertThat(fx.claimDue()).isEmpty();clock.advance(60);
        var recovered=fx.claimDue().orElseThrow();assertThat(recovered.owner()).isNotEqualTo(old.owner());
        assertThat(fx.accept(old,fetched())).isFalse();fx.fail(old,"FX_TIMEOUT");
        assertThat(jdbc.queryForObject("SELECT lease_owner FROM fx_fetch_control WHERE id=1",String.class)).isEqualTo(recovered.owner());
        assertThat(fx.accept(recovered,fetched())).isTrue();assertThat(count("fx_snapshots")).isEqualTo(1);assertThat(fx.claimDue()).isEmpty();
    }
    @Test @Transactional void sameSourceResponseIsDeduplicatedWithoutRefreshingOriginalAge(){
        var response=fetched();assertThat(fx.accept(fx.claimDue().orElseThrow(),response)).isTrue();long id=lastSnapshot();
        clock.advance(86400);due();var repeat=new FxResponseParser.Fetched(response.rate(),response.sourceUpdatedAt(),response.nextUpdateAt(),clock.instant(),0,response.responseHash());
        assertThat(fx.accept(fx.claimDue().orElseThrow(),repeat)).isTrue();assertThat(lastSnapshot()).isEqualTo(id);assertThat(count("fx_snapshots")).isEqualTo(1);
        LocalDateTime originalFetch=jdbc.queryForObject("SELECT fetched_at FROM fx_snapshots WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class),id);
        LocalDateTime originalSource=jdbc.queryForObject("SELECT source_updated_at FROM fx_snapshots WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class),id);
        assertThat(originalFetch).isEqualTo(utc(response.fetchedAt()));assertThat(originalSource).isEqualTo(utc(response.sourceUpdatedAt()));
        assertThat(jdbc.queryForObject("SELECT provider_uri FROM fx_snapshots WHERE id=?",String.class,id)).isEqualTo(FxResponseParser.PROVIDER_URI);
    }
    @Test @Transactional void retryIsBoundedAndKeepsLastValidSnapshot(){
        assertThat(fx.accept(fx.claimDue().orElseThrow(),fetched())).isTrue();long id=lastSnapshot();clock.advance(86400);due();
        for(int failure=1;failure<=3;failure++){
            fx.fail(fx.claimDue().orElseThrow(),"unsafe error body");
            assertThat(lastSnapshot()).isEqualTo(id);assertThat(fx.claimDue()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT failure_count FROM fx_fetch_control WHERE id=1",Integer.class)).isEqualTo(failure);
            assertThat(jdbc.queryForObject("SELECT error_code FROM fx_fetch_control WHERE id=1",String.class)).isEqualTo("FX_FETCH_FAILED");
            var due=jdbc.queryForObject("SELECT next_attempt_at FROM fx_fetch_control WHERE id=1",(r,n)->r.getObject(1,LocalDateTime.class));
            assertThat(due).isEqualTo(utc(clock.instant()).plusSeconds(failure==3?86400:3600));clock.advance(failure==3?86400:3600);
        }
        assertThat(fx.claimDue()).isPresent();assertThat(jdbc.queryForObject("SELECT failure_count FROM fx_fetch_control WHERE id=1",Integer.class)).isZero();
    }
    @Test @Transactional void stagingRoundsUnitPriceThenPreservesStockDesiredAndPublicationAndReusesExactSnapshot() throws Exception {
        var products=products();assertThat(fx.accept(fx.claimDue().orElseThrow(),fetched())).isTrue();
        var first=fx.stageLatest().orElseThrow();long generation=generation(first);assertThat(first.productCount()).isEqualTo(2);assertThat(first.outcome()).isEqualTo("CREATED_STAGED");
        assertThat(jdbc.queryForObject("SELECT effective_price_vnd FROM generation_products WHERE generation_id=? AND product_id=?",BigDecimal.class,generation,products.get(0))).isEqualByComparingTo("101");
        assertThat(jdbc.queryForObject("SELECT effective_price_vnd FROM generation_products WHERE generation_id=? AND product_id=?",BigDecimal.class,generation,products.get(1))).isEqualByComparingTo("12345");
        assertThat(jdbc.queryForObject("SELECT fx_snapshot_id FROM generation_products WHERE generation_id=? AND product_id=?",Long.class,generation,products.get(1))).isNull();
        assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(20);
        assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("BOOTSTRAP");
        assertThat(jdbc.queryForObject("SELECT manifest_hash FROM catalog_generations WHERE id=?",String.class,generation)).isNull();
        assertThat(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,generation)).isNull();assertThat(count("catalog_sync_jobs")).isZero();
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=TRUE WHERE id=1");var same=fx.stageLatest().orElseThrow();assertThat(same.generationId()).isEqualTo(first.generationId());assertThat(same.outcome()).isEqualTo("REUSED_STAGED");
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",products.get(0));jdbc.update("UPDATE fx_fetch_control SET stage_pending=TRUE WHERE id=1");
        var disabled=fx.stageLatest().orElseThrow();assertThat(disabled.generationId()).isNotEqualTo(first.generationId());
        assertThat(jdbc.queryForObject("SELECT sellable FROM generation_products WHERE generation_id=? AND product_id=?",Boolean.class,generation(disabled),products.get(0))).isFalse();
        assertThat(jdbc.queryForObject("SELECT sellable FROM generation_products WHERE generation_id=? AND product_id=?",Boolean.class,generation,products.get(0))).isTrue();
        assertThat(jdbc.queryForObject("SELECT source_price_usd FROM product_revisions WHERE product_id=? AND revision_no=1",BigDecimal.class,products.get(0))).isEqualByComparingTo("1.005");
    }
    @Test @Transactional void expiredFxLeavesFixedPriceUsableAndPublicationErrorDefersStage() throws Exception {
        var products=products();assertThat(fx.accept(fx.claimDue().orElseThrow(),fetched())).isTrue();
        jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");assertThat(fx.stageLatest()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT stage_pending FROM fx_fetch_control WHERE id=1",Boolean.class)).isTrue();
        jdbc.update("UPDATE publication_control SET state='BOOTSTRAP' WHERE id=1");clock.advance(72*3600);
        var stage=fx.stageLatest().orElseThrow();long generation=generation(stage);
        assertThat(jdbc.queryForObject("SELECT effective_price_vnd FROM generation_products WHERE generation_id=? AND product_id=?",BigDecimal.class,generation,products.get(0))).isNull();
        assertThat(jdbc.queryForObject("SELECT sellable FROM generation_products WHERE generation_id=? AND product_id=?",Boolean.class,generation,products.get(0))).isFalse();
        assertThat(jdbc.queryForObject("SELECT effective_price_vnd FROM generation_products WHERE generation_id=? AND product_id=?",BigDecimal.class,generation,products.get(1))).isEqualByComparingTo("12345");
    }
    @Test void injectedOuterFailureRollsBackSnapshotAndControlAtomically(){
        var before=jdbc.queryForMap("SELECT state,revision,next_attempt_at,last_attempt_at,last_snapshot_id FROM fx_fetch_control WHERE id=1");
        assertThat(before.get("state")).isEqualTo("IDLE");assertThat(before.get("last_snapshot_id")).isNull();due();
        var claim=fx.claimDue().orElseThrow();long snapshots=count("fx_snapshots");
        try{
            var template=new TransactionTemplate(transactions);
            assertThatThrownBy(()->template.executeWithoutResult(status->{assertThat(fx.accept(claim,fetched())).isTrue();throw new IllegalStateException("SYNTHETIC_FAILURE");})).hasMessage("SYNTHETIC_FAILURE");
            assertThat(count("fx_snapshots")).isEqualTo(snapshots);
            assertThat(jdbc.queryForObject("SELECT lease_owner FROM fx_fetch_control WHERE id=1",String.class)).isEqualTo(claim.owner());
        }finally{
            assertThat(jdbc.update("UPDATE fx_fetch_control SET state='IDLE',revision=?,lease_owner=NULL,lease_until=NULL,next_attempt_at=?,last_attempt_at=? WHERE id=1 AND lease_owner=?",before.get("revision"),before.get("next_attempt_at"),before.get("last_attempt_at"),claim.owner())).isEqualTo(1);
        }
    }
    private List<Long> products() throws Exception {
        String nonce=UUID.randomUUID().toString();var rows=new ArrayList<Map<String,String>>();
        for(int i=0;i<2;i++){var row=row("FX_"+nonce+"_"+i);row.put("category_path","FX_"+nonce+" > Kitchen");row.put("price","1.005");rows.add(row);}
        var file=directory.resolve("synthetic.csv");Files.writeString(file,csv(rows,CatalogSourceReader.HEADERS));
        var receipt=importer.importSnapshot(reader.read(file,CatalogSourceReader.sha256(Files.readAllBytes(file))),10);
        var ids=jdbc.queryForList("SELECT gp.product_id FROM generation_products gp JOIN catalog_generations g ON g.id=gp.generation_id WHERE g.public_id=? ORDER BY gp.product_id",Long.class,receipt.generationId());
        jdbc.update("UPDATE product_revisions SET source_price_usd=1.005 WHERE product_id=?",ids.get(0));
        jdbc.update("UPDATE product_revisions SET pricing_mode='FIXED_VND',fixed_price_vnd=12345 WHERE product_id=?",ids.get(1));return ids;
    }
}
