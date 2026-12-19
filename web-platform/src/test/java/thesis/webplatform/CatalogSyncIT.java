package thesis.webplatform;

import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.*;
import thesis.webplatform.catalog.sync.*;
import thesis.webplatform.pricing.*;
import thesis.webplatform.chat.ChatTurnService;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static thesis.webplatform.catalog.CatalogSourceReaderTest.*;

@SpringBootTest
@ActiveProfiles("db-test")
class CatalogSyncIT {
    @Autowired CatalogFreezeService freeze;
    @Autowired CatalogSyncJobs jobs;
    @Autowired CatalogProofReader proofs;
    @Autowired CatalogPublicationJobs publisher;
    @Autowired CatalogOperatorTransactions operatorTransactions;
    @Autowired ChatTurnService turns;
    @Autowired CatalogSourceReader reader;
    @Autowired CatalogImportService importer;
    @Autowired FxSnapshotService fx;
    @Autowired ExpiredFxCatalogJobs expiredFxJobs;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired MutableClock clock;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ApplicationContext context;
    @TempDir Path directory;
    private final List<String> fixtureProductIds=new ArrayList<>();
    private String fixtureFxHash;
    private final List<String> fixtureFxHashes=new ArrayList<>();
    @TestConfiguration static class Configuration {@Bean @Primary MutableClock syncClock(){return new MutableClock();}}
    static class MutableClock extends Clock {
        volatile Instant current;
        public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return current;}void advance(long seconds){current=current.plusSeconds(seconds);}
    }
    @BeforeEach void guard(){assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");clock.current=Instant.parse("2026-10-10T00:00:00Z");assertThat(context.getBeansOfType(CatalogSyncWorker.class)).isEmpty();}
    private String staged(int count,int descriptionSize) throws Exception {
        var rows=new ArrayList<Map<String,String>>();for(int i=0;i<count;i++){String productId="SYNC_"+UUID.randomUUID().toString().replace("-","")+"_"+i;fixtureProductIds.add(productId);var row=row(productId);row.put("description","a".repeat(descriptionSize));row.put("category_path"," Home  > Kitchen ");row.put("leaf_category"," Kitchen ");rows.add(row);}
        Path file=directory.resolve(UUID.randomUUID()+".csv");Files.writeString(file,csv(rows,CatalogSourceReader.HEADERS));importer.importSnapshot(reader.read(file,CatalogSourceReader.sha256(Files.readAllBytes(file))),10);
        jdbc.update("UPDATE fx_fetch_control SET next_attempt_at=? WHERE id=1",utc());
        fixtureFxHash=UUID.randomUUID().toString().replace("-","").repeat(2);
        fixtureFxHashes.add(fixtureFxHash);
        assertThat(fx.accept(fx.claimDue().orElseThrow(),new FxResponseParser.Fetched(new BigDecimal("100"),clock.instant().minusSeconds(3600),clock.instant().plusSeconds(82800),clock.instant(),0,fixtureFxHash))).isTrue();
        return fx.stageLatest().orElseThrow().generationId();
    }
    private LocalDateTime utc(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private long id(String version){return jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);}
    private Map<String,Object> state(){return jdbc.queryForMap("SELECT state,active_generation_id,revision FROM publication_control WHERE id=1");}
    private CatalogSyncJobs.Claim claim(){return jobs.claimDue().orElseThrow();}
    private void toStatus(){var c=claim();assertThat(c.phase()).isEqualTo("MANIFEST");jobs.progress(c,"ACCEPTED");while(true){c=claim();if(c.phase().equals("CHUNKS"))jobs.progress(c,null);else{assertThat(c.phase()).isEqualTo("PREPARE");jobs.progress(c,"PREPARING");break;}}clock.advance(30);}

    @Test @Transactional void replacesFailedFxWithNewerSnapshotEvenBeforeDeadline() throws Exception {
        var row = row("FX_RECOVERY_" + UUID.randomUUID().toString().replace("-", ""));
        Path input = directory.resolve("fx-recovery.csv");
        Files.writeString(input, csv(List.of(row), CatalogSourceReader.HEADERS));
        importer.importSnapshot(reader.read(input, CatalogSourceReader.sha256(Files.readAllBytes(input))), 10);
        String failed = expiredFxJob();
        jdbc.update("UPDATE catalog_sync_jobs SET preparation_deadline_at=? WHERE generation_id=?",utc().plusMinutes(30),id(failed));
        var previousPublication = state();
        var original = jdbc.queryForMap("SELECT error_code,next_chunk FROM catalog_sync_jobs WHERE generation_id=?", id(failed));
        var candidate = expiredFxJobs.candidate().orElseThrow();

        assertThat(expiredFxJobs.supersede(candidate)).isTrue();
        assertThat(expiredFxJobs.supersede(candidate)).isFalse();
        assertThat(state()).isEqualTo(previousPublication);
        assertThat(jdbc.queryForMap("SELECT error_code,next_chunk FROM catalog_sync_jobs WHERE generation_id=?", id(failed)))
                .isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?", String.class, id(failed)))
                .isEqualTo("SUPERSEDED");

        String replacement = fx.stageLatest().orElseThrow().generationId();
        assertThat(replacement).isNotEqualTo(failed);
        assertThat(jdbc.queryForObject("SELECT parent_id FROM catalog_generations WHERE id=?", Long.class, id(replacement)))
                .isEqualTo(previousPublication.get("active_generation_id"));
        assertThat(jdbc.queryForObject("SELECT fx_snapshot_id FROM catalog_generations WHERE id=?", Long.class, id(replacement)))
                .isEqualTo(jdbc.queryForObject("SELECT last_snapshot_id FROM fx_fetch_control WHERE id=1", Long.class));
    }

    @Test @Transactional void refusesExpiredJobWithActivationLeaseChildOrStaleObservation() {
        String failed = expiredFxJob();
        long generation = id(failed);
        var candidate = expiredFxJobs.candidate().orElseThrow();
        jdbc.update("UPDATE catalog_sync_jobs SET activation_requested=TRUE WHERE generation_id=?", generation);
        assertThat(expiredFxJobs.supersede(candidate)).isFalse();
        jdbc.update("UPDATE catalog_sync_jobs SET activation_requested=FALSE,lease_until=? WHERE generation_id=?", utc().plusMinutes(1), generation);
        assertThat(expiredFxJobs.supersede(candidate)).isFalse();
        jdbc.update("UPDATE catalog_sync_jobs SET lease_until=NULL WHERE generation_id=?", generation);
        jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,state,product_count,schema_version,created_at) VALUES(?,?,'STAGED',0,'catalog-v1',?)",
                UUID.randomUUID().toString(), generation, utc());
        assertThat(expiredFxJobs.supersede(candidate)).isFalse();
        jdbc.update("UPDATE catalog_generations SET parent_id=NULL WHERE parent_id=?", generation);
        jdbc.update("UPDATE publication_control SET revision=revision+1 WHERE id=1");
        assertThat(expiredFxJobs.supersede(candidate)).isFalse();
        assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?", String.class, generation))
                .isEqualTo("FAILED");
    }

    @Test @Transactional void failedFxCanResumeFromPrepareWithoutReupload() {
        String version=expiredFxJob();
        long generation=id(version);
        var previous=state();
        var job=jdbc.queryForObject("SELECT public_id FROM catalog_sync_jobs WHERE generation_id=?",String.class,generation);
        jdbc.update("UPDATE catalog_generations SET fx_snapshot_id=(SELECT last_snapshot_id FROM fx_fetch_control WHERE id=1) WHERE id=?",generation);
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=FALSE WHERE id=1");
        jdbc.update("UPDATE catalog_sync_jobs SET preparation_deadline_at=? WHERE generation_id=?",utc().plusMinutes(30),generation);
        jdbc.update("INSERT INTO catalog_manifests(generation_id,job_public_id,sha256,body,chunk_count,taxonomy_count,frozen_at) VALUES(?,?,?,?,37,0,?)",
                generation,job,"b".repeat(64),new byte[]{1},utc());
        var candidate=expiredFxJobs.retryCandidate().orElseThrow();
        assertThat(expiredFxJobs.resume(candidate)).isTrue();
        assertThat(expiredFxJobs.resume(candidate)).isFalse();
        var resumed=claim();
        assertThat(resumed.phase()).isEqualTo("PREPARE");
        assertThat(resumed.chunk()).isEqualTo(37);
        assertThat(state()).isEqualTo(previous);
    }

    private String expiredFxJob() {
        // Everything in this fixture is rolled back. Keep it independent of persisted test catalogs.
        jdbc.update("UPDATE catalog_sync_jobs SET state='DONE' WHERE state NOT IN ('DONE','SUPERSEDED')");
        jdbc.update("UPDATE fx_fetch_control SET state='IDLE',lease_owner=NULL,lease_until=NULL,next_attempt_at=? WHERE id=1", utc());
        assertThat(fx.accept(fx.claimDue().orElseThrow(), new FxResponseParser.Fetched(
                new BigDecimal("100"), clock.instant().minusSeconds(7200), clock.instant().plusSeconds(82800),
                clock.instant(), 0, UUID.randomUUID().toString().replace("-", "").repeat(2)))).isTrue();
        Long snapshot = jdbc.queryForObject("SELECT last_snapshot_id FROM fx_fetch_control WHERE id=1", Long.class);
        String active = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,fx_snapshot_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,?,'ACTIVE',?,JSON_OBJECT(),0,'catalog-v1',?)",
                active, snapshot, "a".repeat(64), utc());
        jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL WHERE id=1", id(active));
        String version = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,fx_snapshot_id,state,manifest_hash,product_count,schema_version,created_at) VALUES(?,?,?,'PREPARING',?,0,'catalog-v1',?)",
                version, id(active), snapshot, "b".repeat(64), utc());
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,phase,error_code,preparation_deadline_at,next_chunk,created_at,updated_at) VALUES(?,?,'FAILED','STATUS','SYNC_REMOTE_FAILED',?,37,?,?)",
                UUID.randomUUID().toString(), id(version), utc().minusSeconds(1), utc(), utc());
        jdbc.update("UPDATE fx_fetch_control SET last_generation_id=?,stage_pending=FALSE WHERE id=1", id(version));
        jdbc.update("UPDATE fx_fetch_control SET next_attempt_at=? WHERE id=1", utc());
        assertThat(fx.accept(fx.claimDue().orElseThrow(), new FxResponseParser.Fetched(
                new BigDecimal("120"), clock.instant().minusSeconds(1800), clock.instant().plusSeconds(82800),
                clock.instant(), 0, UUID.randomUUID().toString().replace("-", "").repeat(2)))).isTrue();
        return version;
    }

    @Test @Transactional void restartReplaysOnlyUnconfirmedChunkAndPreservesActivePrice() {
        String version = expiredFxJob();
        long generation = id(version);
        var previous = state();
        String job = jdbc.queryForObject("SELECT public_id FROM catalog_sync_jobs WHERE generation_id=?", String.class, generation);
        byte[] pendingChunk = {1, 2, 3};
        jdbc.update("INSERT INTO catalog_manifests(generation_id,job_public_id,sha256,body,chunk_count,taxonomy_count,frozen_at) VALUES(?,?,?,?,3,0,?)",
                generation, job, "b".repeat(64), new byte[]{1}, utc());
        jdbc.update("INSERT INTO catalog_chunks(generation_id,number,sha256,body,product_count) VALUES(?,1,?,?,1)",
                generation, CatalogSourceReader.sha256(pendingChunk), pendingChunk);
        jdbc.update("UPDATE catalog_sync_jobs SET state='UPLOADING',phase='CHUNKS',next_chunk=1,preparation_deadline_at=? WHERE generation_id=?",
                utc().plusHours(1), generation);
        var interrupted = claim();
        assertThat(interrupted.chunk()).isEqualTo(1);
        assertThat(jobs.claimDue()).isEmpty();
        clock.advance(120);
        var resumed = claim();
        assertThat(resumed.chunk()).isEqualTo(1);
        assertThat(jobs.requestBody(resumed)).isEqualTo(pendingChunk);
        assertThat(jobs.progress(interrupted,null)).isFalse();
        assertThat(jobs.progress(resumed,null)).isTrue();
        assertThat(claim().chunk()).isEqualTo(2);
        assertThat(state()).isEqualTo(previous);
    }

    @Test @Transactional void restartReadsPublicationBeforeCommittingNewPrice() {
        String version = expiredFxJob();
        long generation = id(version);
        var previous = state();
        jdbc.update("UPDATE catalog_generations SET state='READY',proof_json=JSON_OBJECT() WHERE id=?",generation);
        jdbc.update("UPDATE catalog_sync_jobs SET state='READY',phase='WAIT_PROOF' WHERE generation_id=?",generation);
        var beforePost = publicationClaim();
        assertThat(beforePost.action()).isEqualTo("ACTIVE");
        assertThat(publisher.observedPrevious(beforePost)).isTrue();
        var lostAck = publicationClaim();
        assertThat(lostAck.action()).isEqualTo("ACTIVATE");
        assertThat(state().get("active_generation_id")).isEqualTo(previous.get("active_generation_id"));
        assertThat(publisher.claimDue()).isEmpty();
        clock.advance(120);
        var resumed = publicationClaim();
        assertThat(resumed.action()).isEqualTo("ACTIVE");
        assertThat(publisher.acknowledged(lostAck)).isFalse();
        assertThat(publisher.finish(resumed)).isTrue();
        assertThat(state().get("active_generation_id")).isEqualTo(generation);
        assertThat(state().get("state")).isEqualTo("AVAILABLE");
    }
    @Test @Transactional void exactChunksTaxonomyRawDictionaryAndPricesFreezeWithoutPublishing() throws Exception {
        var before=state();String version=staged(60,50000);var receipt=freeze.freeze(version);assertThat(receipt.productCount()).isEqualTo(60);assertThat(receipt.chunks()).isGreaterThan(1);assertThat(receipt.taxonomyCount()).isEqualTo(2);
        byte[] bytes=jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,id(version));var manifest=json.readTree(bytes);
        assertThat(CatalogSourceReader.sha256(bytes)).isEqualTo(receipt.manifestSha256());assertThat(manifest.path("job_id").asString()).isEqualTo(receipt.jobId());assertThat(manifest.path("parent_version").isNull()).isTrue();assertThat(manifest.path("fx_snapshot").path("rate").asString()).isEqualTo("100");
        int products=0;for(var chunk:jdbc.queryForList("SELECT number,body,sha256 FROM catalog_chunks WHERE generation_id=? ORDER BY number",id(version))){byte[] body=(byte[])chunk.get("body");assertThat(body.length).isLessThanOrEqualTo(CatalogFreezeService.MAX_BODY);assertThat(CatalogSourceReader.sha256(body)).isEqualTo(chunk.get("sha256"));for(var p:json.readTree(body).path("products")){products++;assertThat(p.path("effective_price_vnd").isIntegralNumber()).isTrue();assertThat(p.path("effective_price_vnd").asLong()).isEqualTo(2495);assertThat(p.path("attributes").properties()).hasSize(39);assertThat(p.path("attributes").path("details_json").isString()).isTrue();}}
        assertThat(products).isEqualTo(60);assertThat(state()).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(600);
    }
    @Test @Transactional void repeatFreezeReusesExactBytesDespiteDesiredAndDisableChanges() throws Exception {
        String version=staged(1,0);var first=freeze.freeze(version);byte[] before=jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,id(version));
        jdbc.update("UPDATE products SET immediate_disabled=TRUE");jdbc.update("UPDATE product_revisions SET title='Later desired title' WHERE revision_no=1");
        var second=freeze.freeze(version);assertThat(second.outcome()).isEqualTo("REUSED_FROZEN_BYTES");assertThat(second.jobId()).isEqualTo(first.jobId());assertThat(second.manifestSha256()).isEqualTo(first.manifestSha256());assertThat(jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,id(version))).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(1);
    }
    @Test @Transactional void laterCategoryDoesNotEnterEarlierGenerationAndQueuedJobIsReused() throws Exception {
        String version=staged(1,0);String job=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,error_code,created_at,updated_at) VALUES(?,?,'QUEUED','SYNC_MANIFEST_PENDING',?,?)",job,id(version),utc(),utc());
        assertThat(jobs.claimDue()).isEmpty();assertThat(jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs",LocalDateTime.class)).isNull();
        String category=UUID.randomUUID().toString(),name="Later taxonomy";jdbc.update("INSERT INTO categories(public_id,name,normalized_path,path_hash,state,source,created_at,updated_at) VALUES(?,?,?,?,'PENDING','ADMIN',?,?)",category,name,name,CatalogSourceReader.sha256(name.getBytes(StandardCharsets.UTF_8)),utc(),utc());
        var receipt=freeze.freeze(version);assertThat(receipt.taxonomyCount()).isEqualTo(2);assertThat(receipt.jobId()).isEqualTo(job);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs",Long.class)).isEqualTo(1);assertThat(claim().jobId()).isEqualTo(job);
    }
    @Test @Transactional void earliestUnfrozenJobBlocksFrozenFollowerWithoutLeaseOrHttp() throws Exception {
        String version=staged(1,0);freeze.freeze(version);long generation=id(version);
        var original=jdbc.queryForMap("SELECT id,public_id FROM catalog_sync_jobs WHERE generation_id=?",generation);jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",generation);
        var older=jdbc.queryForList("SELECT id FROM catalog_generations WHERE id<>? ORDER BY id",Long.class,generation).get(0);
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'QUEUED',?,?)",UUID.randomUUID().toString(),older,utc(),utc());
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'QUEUED',?,?)",original.get("public_id"),generation,utc(),utc());
        assertThat(jobs.claimDue()).isEmpty();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE lease_owner IS NOT NULL OR preparation_deadline_at IS NOT NULL",Long.class)).isZero();
    }
    @Test @Transactional void editedDatasetRevisionProjectsManualContentWithoutChangingRawRevision() throws Exception {
        String version=staged(1,0);
        // No real account mutation: explicit test identity with minimum DB-required fields.
        String account=UUID.randomUUID().toString();jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'Synthetic','synthetic-only','ADMIN',FALSE,FALSE,0,0,?,?)",account,account+"@example.invalid",account+"@example.invalid",utc(),utc());
        long actor=jdbc.queryForObject("SELECT id FROM accounts WHERE public_id=?",Long.class,account);
        jdbc.update("UPDATE product_revisions SET actor_id=?",actor);
        String raw=jdbc.queryForObject("SELECT attributes FROM product_revisions LIMIT 1",String.class);
        assertThat(freeze.freeze(version).outcome()).isEqualTo("FROZEN_NOT_PUBLISHED");
        assertThat(jdbc.queryForObject("SELECT attributes FROM product_revisions LIMIT 1",String.class)).isEqualTo(raw);
        var projected=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_chunks WHERE generation_id=? AND number=0",byte[].class,id(version))).path("products").get(0).path("attributes");
        assertThat(projected.path("embedding_text").asString()).contains("title:");assertThat(projected.path("size_dim1_cm").isNull()).isTrue();
    }
    @Test @Transactional void rejectsInvalidSnapshotsAndReplaysExpiredFxWithoutRepricingHistory() throws Exception {
        String version=staged(1,0);long generation=id(version);jdbc.update("UPDATE generation_products SET effective_price_vnd=1 WHERE generation_id=?",generation);
        assertThatThrownBy(()->freeze.freeze(version)).hasMessage("SYNC_PRICE_INVALID");jdbc.update("UPDATE generation_products SET effective_price_vnd=2495 WHERE generation_id=?",generation);
        jdbc.update("UPDATE categories SET normalized_path='invalid' WHERE parent_id IS NOT NULL");assertThatThrownBy(()->freeze.freeze(version)).hasMessage("SYNC_TAXONOMY_INVALID");jdbc.update("UPDATE categories SET normalized_path='Home > Kitchen' WHERE parent_id IS NOT NULL");
        jdbc.update("UPDATE product_revisions SET attributes=JSON_SET(attributes,'$.description',REPEAT('a',300000))");assertThatThrownBy(()->freeze.freeze(version)).hasMessage("SYNC_PRODUCT_SIZE_LIMIT");jdbc.update("UPDATE product_revisions SET attributes=JSON_SET(attributes,'$.description',NULL)");
        clock.advance(72*3600);assertThat(freeze.freeze(version).outcome()).isEqualTo("FROZEN_NOT_PUBLISHED");
        var historical=json.readTree(jdbc.queryForObject("SELECT body FROM catalog_chunks WHERE generation_id=? AND number=0",byte[].class,generation)).path("products").get(0);
        assertThat(historical.path("effective_price_vnd").asInt()).isEqualTo(2495);
        assertThat(jdbc.queryForObject("SELECT gp.effective_price_vnd FROM generation_products gp WHERE gp.generation_id=? LIMIT 1",BigDecimal.class,generation)).isEqualByComparingTo("2495");
    }
    @Test @Transactional void checkpointReplayLeaseExpiryAndLateResultsAreFenced() throws Exception {
        String version=staged(1,0);freeze.freeze(version);var old=claim();byte[] bytes=jobs.requestBody(old);assertThat(jobs.claimDue()).isEmpty();clock.advance(120);var recovered=claim();assertThat(recovered.phase()).isEqualTo("MANIFEST");assertThat(jobs.requestBody(recovered)).isEqualTo(bytes);
        assertThat(jobs.progress(old,"ACCEPTED")).isFalse();assertThat(jobs.fail(old,new CatalogSyncException("SYNC_TIMEOUT",true))).isFalse();assertThat(jobs.progress(recovered,"ACCEPTED")).isTrue();var chunk=claim();assertThat(chunk.phase()).isEqualTo("CHUNKS");assertThat(jobs.progress(chunk,null)).isTrue();var prepare=claim();assertThat(prepare.phase()).isEqualTo("PREPARE");var payload=json.readTree(jobs.requestBody(prepare));assertThat(payload.path("job_id").asString()).isEqualTo(prepare.jobId());assertThat(payload.path("manifest_sha256").asString()).isEqualTo(prepare.manifestHash());
    }
    @Test @Transactional void waitingForMissingUpstreamDoesNotExpireBeforeFirstClaim() throws Exception {
        String version=staged(1,0);freeze.freeze(version);clock.advance(7*86400);var c=claim();assertThat(c.phase()).isEqualTo("MANIFEST");LocalDateTime deadline=jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class),c.id());assertThat(deadline).isEqualTo(utc().plusHours(24));jobs.progress(c,"ACCEPTED");clock.advance(120);var second=claim();LocalDateTime retained=jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class),second.id());assertThat(retained).isEqualTo(deadline);
    }
    @Test @Transactional void retriesAreBoundedAndPermanentFailureBlocksFollowingGeneration() throws Exception {
        String first=staged(1,0);freeze.freeze(first);String second=staged(1,0);
        // A queued child waits for its parent to become active; it cannot freeze against the old pointer.
        assertThat(jdbc.queryForObject("SELECT parent_id FROM catalog_generations WHERE id=?",Long.class,id(second))).isEqualTo(id(first));
        assertThatThrownBy(()->freeze.freeze(second)).hasMessage("SYNC_PARENT_MISMATCH");
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'QUEUED',?,?)",UUID.randomUUID().toString(),id(second),utc(),utc());
        for(int i=0;i<5;i++){var c=claim();assertThat(c.version()).isEqualTo(first);jobs.fail(c,new CatalogSyncException("SYNC_TIMEOUT",true));if(i<4){assertThat(jobs.claimDue()).isEmpty();clock.advance(new long[]{5,15,60,300}[i]);}}
        assertThat(jobs.claimDue()).isEmpty();assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(first))).isEqualTo("FAILED");assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(second))).isEqualTo("QUEUED");assertThat(state().get("state")).isEqualTo("BOOTSTRAP");
    }
    @Test @Transactional void historicalUnverifiedParkResumesStatusWithoutMakingCatalogActive() throws Exception {
        String version=staged(1,0);freeze.freeze(version);toStatus();jobs.progress(claim(),"READY");assertThat(jobs.claimDue()).isEmpty();assertThat(jdbc.queryForObject("SELECT phase FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(version))).isEqualTo("WAIT_PROOF");assertThat(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,id(version))).isNull();assertThat(state().get("state")).isEqualTo("BOOTSTRAP");assertThat(state().get("active_generation_id")).isNull();clock.advance(30);assertThat(claim().phase()).isEqualTo("STATUS");
    }
    // Synthetic index refs/hashes below exercise web transactions, not AI readiness.
    private tools.jackson.databind.JsonNode syntheticProof(String version){
        var manifest=jdbc.queryForMap("SELECT body,sha256,job_public_id FROM catalog_manifests WHERE generation_id=?",id(version));
        var builder=new CatalogProofVerifier.Builder(version,(String)manifest.get("job_public_id"),(String)manifest.get("sha256"),(byte[])manifest.get("body"));
        for(var row:jdbc.queryForList("SELECT number,body FROM catalog_chunks WHERE generation_id=? ORDER BY number",id(version)))builder.accept(((Number)row.get("number")).intValue(),(byte[])row.get("body"));
        var e=builder.finish();var proof=json.createObjectNode();
        proof.put("version",version).put("job_id",e.job()).put("manifest_sha256",e.manifestHash()).put("schema_version","catalog-v1").put("proof_schema_version","catalog-proof-v1").put("product_count",e.count()).put("unique_id_count",e.count());
        var hashes=proof.putArray("chunk_hashes");e.chunks().forEach(hashes::add);String attempt=UUID.randomUUID().toString();
        for(String component:List.of("products","categories"))proof.putObject(component.equals("products")?"product_index":"category_index").put("ref","catalog:"+version+"/"+attempt+"/"+component).put("sha256","a".repeat(64)).put("count",component.equals("products")?e.count():e.categories().size()).put("dimension",384).put("space","cosine").put("model_version",CatalogProofVerifier.MODEL);
        proof.putObject("catalog").put("sha256",e.catalogHash()).put("full_content_validation","PASS");
        proof.putObject("pricing").put("sha256",e.pricingHash()).put("fx_snapshot_id",e.fx()).put("rounding","HALF_UP").put("max_age_hours",72).put("eligibility_rechecked_at_query",true);
        var taxonomy=proof.putObject("taxonomy").put("sha256",e.taxonomyHash()).put("count",e.categories().size());var duplicates=taxonomy.putArray("duplicate_leaf_labels");e.duplicateLeaves().forEach(duplicates::add);
        var queries=proof.putObject("queries");for(String component:List.of("products","categories")){var ids=component.equals("products")?e.products():e.categories();var query=queries.putObject(component).put("outcome",ids.isEmpty()?"EMPTY":"PASS").put("cosine_distance_checked",true);var results=query.putArray("ids");ids.stream().sorted().limit(5).forEach(results::add);}
        return proof;
    }
    private CatalogProofVerifier.Expected verified(CatalogSyncJobs.Claim c,tools.jackson.databind.JsonNode proof){return proofs.verify(c.generationId(),c.version(),c.jobId(),c.manifestHash(),proof);}
    @Test @Transactional void verifiedProofIsStoredAtomicallyAsReadyWithoutChangingPublication() throws Exception {
        String version=staged(1,0);freeze.freeze(version);toStatus();var c=claim();var before=state();var proof=syntheticProof(version);var expected=verified(c,proof);
        assertThat(jobs.ready(c,expected,proof)).isTrue();assertThat(jobs.ready(c,expected,proof)).isFalse();assertThat(jobs.claimDue()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,c.generationId())).isEqualTo("READY");
        assertThat(json.readTree(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,c.generationId()))).isEqualTo(json.readTree(json.writeValueAsString(proof)));
        assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE id=?",String.class,c.id())).isEqualTo("READY");assertThat(state()).isEqualTo(before);
    }
    @Test @Transactional void lateProofCannotWriteAfterLeaseTakeoverOrControlRevisionChange() throws Exception {
        String version=staged(1,0);freeze.freeze(version);toStatus();var old=claim();var proof=syntheticProof(version);var expected=verified(old,proof);
        clock.advance(120);var replacement=claim();assertThat(jobs.ready(old,expected,proof)).isFalse();
        jdbc.update("UPDATE publication_control SET revision=revision+1 WHERE id=1");assertThat(jobs.ready(replacement,expected,proof)).isFalse();
        assertThat(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,id(version))).isNull();assertThat(state().get("active_generation_id")).isNull();
    }
    @Test @Transactional void invalidProofOrCorruptFrozenBytesCannotStoreReady() throws Exception {
        String version=staged(1,0);freeze.freeze(version);toStatus();var c=claim();var proof=syntheticProof(version);
        ((tools.jackson.databind.node.ObjectNode)proof.path("pricing")).put("sha256","b".repeat(64));assertThatThrownBy(()->verified(c,proof)).hasMessage("SYNC_PROOF_INVALID");
        var good=syntheticProof(version);jdbc.update("UPDATE catalog_chunks SET body=? WHERE generation_id=? AND number=0",new byte[]{'{','}'},id(version));assertThatThrownBy(()->verified(c,good)).hasMessage("SYNC_PROOF_INVALID");
        assertThat(jdbc.queryForObject("SELECT proof_json FROM catalog_generations WHERE id=?",String.class,id(version))).isNull();assertThat(state().get("state")).isEqualTo("BOOTSTRAP");
    }
    private String readyGeneration() throws Exception {
        String version=staged(1,0);freeze.freeze(version);toStatus();var c=claim();var proof=syntheticProof(version);assertThat(jobs.ready(c,verified(c,proof),proof)).isTrue();return version;
    }
    private CatalogPublicationJobs.Claim publicationClaim(){return publisher.claimDue().orElseThrow();}
    private CatalogOperatorTransactions.Identity operatorIdentity(String version){
        var row=jdbc.queryForMap("SELECT j.public_id job,j.revision,g.manifest_hash FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE g.public_id=?",version);
        return new CatalogOperatorTransactions.Identity(version,(String)row.get("job"),(String)row.get("manifest_hash"),((Number)state().get("revision")).longValue(),((Number)row.get("revision")).longValue());
    }
    private CatalogOperatorService operator(CatalogSyncHttpClient http){return new CatalogOperatorService(jdbc,http,proofs,operatorTransactions,jobs,publisher,new CatalogRollbackService(jdbc,http,proofs,publisher,json),json,freeze,fx,null);}
    private String operatorError()throws Exception{
        String version=readyGeneration();publisher.fail(publicationClaim(),new CatalogSyncException("SYNC_TEST_PERMANENT_FAILURE"));return version;
    }
    private tools.jackson.databind.JsonNode bootstrapResponse(){return json.createObjectNode().put("state","BOOTSTRAP").put("revision",0).putNull("active_version").putNull("manifest_sha256").putNull("fx_snapshot_id").putNull("proof");}
    @Test @Transactional void operatorReconcilesVerifiedTargetOnlyToSwitchingThenWorkerReadbackFinishes()throws Exception{
        String version=operatorError();var before=jdbc.queryForMap("SELECT parent_id,manifest_hash,proof_json,fx_snapshot_id FROM catalog_generations WHERE id=?",id(version));
        var deadline=jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE generation_id=?",LocalDateTime.class,id(version));
        var http=mock(CatalogSyncHttpClient.class);when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenReturn(activeResponse(version));
        operator(http).reconcileError(operatorIdentity(version));assertThat(state().get("state")).isEqualTo("SWITCHING");assertThat(state().get("active_generation_id")).isNull();
        assertThat(jdbc.queryForMap("SELECT parent_id,manifest_hash,proof_json,fx_snapshot_id FROM catalog_generations WHERE id=?",id(version))).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE generation_id=?",LocalDateTime.class,id(version))).isEqualTo(deadline);
        new CatalogPublicationWorker(publisher,http,proofs,json).poll();assertThat(state().get("state")).isEqualTo("AVAILABLE");assertThat(state().get("active_generation_id")).isEqualTo(id(version));
        verify(http,times(2)).execute(anyString(),eq("ACTIVE"),eq(0),isNull());verify(http,never()).execute(anyString(),eq("ACTIVATE"),anyInt(),any());
    }
    @Test @Transactional void operatorPreviousBootstrapResumesByGetWithoutDirectlyOpeningGate()throws Exception{
        String version=operatorError();var http=mock(CatalogSyncHttpClient.class);when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenReturn(bootstrapResponse());
        operator(http).reconcileError(operatorIdentity(version));assertThat(state().get("state")).isEqualTo("SWITCHING");
        assertThat(publicationClaim().action()).isEqualTo("ACTIVE");assertThat(state().get("active_generation_id")).isNull();
    }
    @Test @Transactional void operatorVerifiedPreviousPreservesCurrentPointerAndImmutableTargetLineage()throws Exception{
        String previous=readyGeneration();publishSyntheticFixture();String target=operatorError();
        var http=mock(CatalogSyncHttpClient.class);when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenReturn(activeResponse(previous));
        operator(http).reconcileError(operatorIdentity(target));assertThat(state().get("active_generation_id")).isEqualTo(id(previous));assertThat(state().get("state")).isEqualTo("SWITCHING");
        assertThat(jdbc.queryForObject("SELECT parent_id FROM catalog_generations WHERE id=?",Long.class,id(target))).isEqualTo(id(previous));
    }
    @Test @Transactional void operatorRejectsDifferentRemotePointerAndProofWithoutReopeningError()throws Exception{
        String version=operatorError();var http=mock(CatalogSyncHttpClient.class);var remote=(tools.jackson.databind.node.ObjectNode)activeResponse(version);String other=UUID.randomUUID().toString();
        remote.put("active_version",other);((tools.jackson.databind.node.ObjectNode)remote.path("proof")).put("version",other);when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenReturn(remote);
        var before=state();var identity=operatorIdentity(version);assertThatThrownBy(()->operator(http).reconcileError(identity)).hasMessage("SYNC_ACTIVE_POINTER_MISMATCH");assertThat(state()).isEqualTo(before);
        var bad=activeResponse(version);((tools.jackson.databind.node.ObjectNode)bad.path("proof").path("product_index")).put("sha256","b".repeat(64));when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenReturn(bad);
        assertThatThrownBy(()->operator(http).reconcileError(identity)).hasMessage("SYNC_ACTIVE_PROOF_MISMATCH");assertThat(state()).isEqualTo(before);
    }
    @Test @Transactional void operatorFreshProofCannotCommitAfterControlChangesDuringHttp()throws Exception{
        String version=operatorError();var http=mock(CatalogSyncHttpClient.class);
        when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenAnswer(invocation->{jdbc.update("UPDATE publication_control SET revision=revision+1 WHERE id=1");return activeResponse(version);});
        var identity=operatorIdentity(version);assertThatThrownBy(()->operator(http).reconcileError(identity)).hasMessage("SYNC_OPERATOR_STALE_REVISION");
        assertThat(state().get("state")).isEqualTo("ERROR");assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(version))).isEqualTo("FAILED");
    }
    @Test @Transactional void operatorRejectsLiveLeaseAndProcessingChatBeforeRemoteRead()throws Exception{
        String version=operatorError();var http=mock(CatalogSyncHttpClient.class);var identity=operatorIdentity(version);
        jdbc.update("UPDATE catalog_sync_jobs SET lease_until=? WHERE generation_id=?",utc().plusSeconds(120),id(version));
        assertThatThrownBy(()->operator(http).reconcileError(identity)).hasMessage("SYNC_OPERATOR_LIVE_LEASE");
        jdbc.update("UPDATE catalog_sync_jobs SET lease_until=NULL WHERE generation_id=?",id(version));
        String conversation=UUID.randomUUID().toString();jdbc.update("INSERT INTO conversations(public_id,guest_session_hash,generation_id,state,created_at,updated_at) VALUES(?, ?,?,'ACTIVE',?,?)",conversation,"b".repeat(64),id(version),utc(),utc());long cid=jdbc.queryForObject("SELECT id FROM conversations WHERE public_id=?",Long.class,conversation);
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,status,worker_claim_id,lease_until,binding_revision,requested_generation_id,allowed_pricing_modes,received_at) VALUES(?,?,1,?,'Synthetic operator guard',?,'PROCESSING',?,?,0,?,JSON_ARRAY('FIXED_VND'),?)",cid,UUID.randomUUID().toString(),UUID.randomUUID().toString(),"a".repeat(64),UUID.randomUUID().toString(),utc().minusSeconds(1),id(version),utc());
        assertThatThrownBy(()->operator(http).reconcileError(identity)).hasMessage("SYNC_OPERATOR_CHAT_NOT_DRAINED");verifyNoInteractions(http);assertThat(state().get("state")).isEqualTo("ERROR");
    }
    @Test @Transactional void operatorRetryPreservesDeadlineBytesAndFifoAndRejectsStaleRevision()throws Exception{
        String version=staged(1,0);freeze.freeze(version);var c=claim();jobs.fail(c,new CatalogSyncException("SYNC_AUTH_REJECTED"));
        var identity=operatorIdentity(version);byte[] manifest=jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,id(version));var deadline=jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE generation_id=?",LocalDateTime.class,id(version));
        var http=mock(CatalogSyncHttpClient.class);when(http.execute(anyString(),eq("ACTIVE"),eq(0),isNull())).thenReturn(bootstrapResponse());operator(http).retryFailed(identity);
        assertThat(jdbc.queryForObject("SELECT preparation_deadline_at FROM catalog_sync_jobs WHERE generation_id=?",LocalDateTime.class,id(version))).isEqualTo(deadline);assertThat(jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,id(version))).isEqualTo(manifest);
        assertThatThrownBy(()->operator(http).retryFailed(identity)).hasMessage("SYNC_OPERATOR_STALE_REVISION");assertThat(claim().version()).isEqualTo(version);
    }
    @Test @Transactional void operatorExpiredPreparationCannotRenewDeadlineOrReadRemote()throws Exception{
        String version=staged(1,0);freeze.freeze(version);jobs.fail(claim(),new CatalogSyncException("SYNC_AUTH_REJECTED"));var identity=operatorIdentity(version);clock.advance(86400);
        var http=mock(CatalogSyncHttpClient.class);assertThatThrownBy(()->operator(http).retryFailed(identity)).hasMessage("SYNC_OPERATOR_DEADLINE_EXPIRED");verifyNoInteractions(http);assertThat(state().get("state")).isEqualTo("BOOTSTRAP");
    }
    @Test @Transactional void operatorStatusDoesNotClaimJobOrCallHttpAndNamesUnfrozenGate()throws Exception{
        String version=staged(1,0);
        // Initial FX staging alone has no queued job until freeze; model the explicit W10 pending enqueue here.
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'QUEUED',?,?)",UUID.randomUUID().toString(),id(version),utc(),utc());
        var http=mock(CatalogSyncHttpClient.class);var before=state();var status=operator(http).status();
        assertThat(status.get("fifo_blocker")).isEqualTo("FROZEN_ARTIFACT_REQUIRED");assertThat(state()).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT lease_owner FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(version))).isNull();verifyNoInteractions(http);
    }
    private void publishSyntheticFixture() {
        publisher.observedPrevious(publicationClaim());publisher.acknowledged(publicationClaim());publisher.finish(publicationClaim());
    }
    @Test @Transactional void publicationStartsWithReadAndCrashBeforePostRecoversByRead() throws Exception {
        String version=readyGeneration();long inventory=jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class);var read=publicationClaim();
        assertThat(read.action()).isEqualTo("ACTIVE");assertThat(state().get("state")).isEqualTo("SWITCHING");assertThat(state().get("active_generation_id")).isNull();assertThat(jobs.claimDue()).isEmpty();
        publisher.observedPrevious(read);var post=publicationClaim();assertThat(post.action()).isEqualTo("ACTIVATE");var command=json.readTree(publisher.activationBody(post));assertThat(command.path("expected_active_version").isNull()).isTrue();assertThat(command.path("job_id").asString()).isEqualTo(post.job());
        clock.advance(120);var recovered=publicationClaim();assertThat(recovered.action()).isEqualTo("ACTIVE");assertThat(publisher.acknowledged(post)).isFalse();assertThat(publisher.fail(post,new CatalogSyncException("SYNC_TIMEOUT",true))).isFalse();
        publisher.observedPrevious(recovered);var retry=publicationClaim();assertThat(retry.action()).isEqualTo("ACTIVATE");publisher.acknowledged(retry);assertThat(state().get("state")).isEqualTo("SWITCHING");
        assertThat(publisher.finish(publicationClaim())).isTrue();assertThat(state().get("state")).isEqualTo("AVAILABLE");assertThat(state().get("active_generation_id")).isEqualTo(id(version));
        assertThat(jdbc.queryForObject("SELECT SUM(on_hand) FROM inventory",Long.class)).isEqualTo(inventory);assertThat(jdbc.queryForObject("SELECT SUM(reserved) FROM inventory",Long.class)).isZero();assertThat(publisher.claimDue()).isEmpty();
    }
    @Test @Transactional void postTimeoutSchedulesReadbackAndLateOwnerCannotOpenGate() throws Exception {
        readyGeneration();publisher.observedPrevious(publicationClaim());var post=publicationClaim();assertThat(publisher.fail(post,new CatalogSyncException("SYNC_TIMEOUT",true))).isTrue();assertThat(publisher.claimDue()).isEmpty();clock.advance(5);
        var read=publicationClaim();assertThat(read.action()).isEqualTo("ACTIVE");clock.advance(120);var takeover=publicationClaim();assertThat(publisher.finish(read)).isFalse();assertThat(state().get("state")).isEqualTo("SWITCHING");assertThat(publisher.finish(takeover)).isTrue();
    }
    @Test @Transactional void publicationControlRevisionFencesOtherwiseValidActiveProof() throws Exception {
        readyGeneration();var read=publicationClaim();jdbc.update("UPDATE publication_control SET revision=revision+1 WHERE id=1");assertThat(publisher.finish(read)).isFalse();assertThat(publisher.observedPrevious(read)).isFalse();assertThat(publisher.fail(read,new CatalogSyncException("SYNC_ACTIVE_POINTER_MISMATCH"))).isFalse();assertThat(state().get("state")).isEqualTo("SWITCHING");
    }
    @Test @Transactional void repeatedReadbackOfPreviousAfterAckIsBoundedAndFailsClosed() throws Exception {
        readyGeneration();for(int attempt=0;attempt<5;attempt++){publisher.observedPrevious(publicationClaim());publisher.acknowledged(publicationClaim());}
        publisher.observedPrevious(publicationClaim());assertThat(state().get("state")).isEqualTo("ERROR");assertThat(state().get("active_generation_id")).isNull();assertThat(publisher.claimDue()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT error_code FROM catalog_sync_jobs WHERE state='FAILED'",String.class)).isEqualTo("SYNC_ACTIVATION_NOT_CONFIRMED");
    }
    @Test @Transactional void switchingDrainsEvenExpiredOldTurnUntilRecoveryMarksUnknown() throws Exception {
        String old=readyGeneration();publishSyntheticFixture();String newer=readyGeneration();String conversation=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO conversations(public_id,guest_session_hash,generation_id,state,created_at,updated_at) VALUES(?, ?,?,'ACTIVE',?,?)",conversation,"b".repeat(64),id(old),utc(),utc());long cid=jdbc.queryForObject("SELECT id FROM conversations WHERE public_id=?",Long.class,conversation);
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,status,worker_claim_id,lease_until,binding_revision,requested_generation_id,allowed_pricing_modes,received_at) VALUES(?,?,1,?,'Synthetic only',?,'PROCESSING',?,?,0,?,JSON_ARRAY('FIXED_VND'),?)",cid,UUID.randomUUID().toString(),UUID.randomUUID().toString(),"a".repeat(64),UUID.randomUUID().toString(),utc().minusSeconds(1),id(old),utc());long turn=jdbc.queryForObject("SELECT id FROM chat_turns WHERE conversation_id=?",Long.class,cid);jdbc.update("UPDATE conversations SET processing_turn_id=? WHERE id=?",turn,cid);
        assertThat(publisher.claimDue()).isEmpty();assertThat(state().get("state")).isEqualTo("SWITCHING");assertThat(state().get("active_generation_id")).isEqualTo(id(old));
        clock.advance(5);assertThat(publisher.claimDue()).isEmpty();assertThat(turns.recoverExpired(cid)).isTrue();assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,turn)).isEqualTo("UNKNOWN");clock.advance(5);
        var read=publicationClaim();assertThat(read.version()).isEqualTo(newer);assertThat(read.previousVersion()).isEqualTo(old);publisher.observedPrevious(read);var post=publicationClaim();assertThat(json.readTree(publisher.activationBody(post)).path("expected_active_version").asString()).isEqualTo(old);
        publisher.acknowledged(post);publisher.finish(publicationClaim());assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,id(old))).isEqualTo("RETIRED");assertThat(state().get("active_generation_id")).isEqualTo(id(newer));
    }
    private tools.jackson.databind.JsonNode activeResponse(String version){
        var row=jdbc.queryForMap("SELECT manifest_hash,proof_json FROM catalog_generations WHERE id=?",id(version));var proof=json.readTree((String)row.get("proof_json"));
        var response=json.createObjectNode().put("active_version",version).put("manifest_sha256",(String)row.get("manifest_hash")).put("state","ACTIVE").put("revision",1);response.set("fx_snapshot_id",proof.path("pricing").path("fx_snapshot_id"));response.set("proof",proof);return response;
    }
    @Test @Transactional void workerReadsActiveAndFullProofBeforeOpeningWebGate() throws Exception {
        String version=readyGeneration();var http=mock(CatalogSyncHttpClient.class);var activated=new java.util.concurrent.atomic.AtomicBoolean();
        when(http.execute(eq(version),anyString(),eq(0),any())).thenAnswer(call->{String action=call.getArgument(1);if(action.equals("ACTIVATE")){activated.set(true);var response=(tools.jackson.databind.node.ObjectNode)activeResponse(version);var c=jdbc.queryForMap("SELECT j.public_id,g.manifest_hash FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE g.public_id=?",version);response.put("version",version).put("job_id",(String)c.get("public_id"));return response;}
            return activated.get()?activeResponse(version):json.createObjectNode().putNull("active_version").putNull("manifest_sha256").putNull("fx_snapshot_id").putNull("proof").put("state","BOOTSTRAP").put("revision",0);});
        var worker=new CatalogPublicationWorker(publisher,http,proofs,json);worker.poll();assertThat(state().get("state")).isEqualTo("SWITCHING");worker.poll();assertThat(state().get("state")).isEqualTo("SWITCHING");worker.poll();assertThat(state().get("state")).isEqualTo("AVAILABLE");verify(http,times(2)).execute(eq(version),eq("ACTIVE"),eq(0),isNull());verify(http,times(1)).execute(eq(version),eq("ACTIVATE"),eq(0),any(byte[].class));
    }
    @Test @Transactional void differentActiveIndexProofNeverOpensGate() throws Exception {
        String version=readyGeneration();var bad=activeResponse(version);((tools.jackson.databind.node.ObjectNode)bad.path("proof").path("product_index")).put("sha256","b".repeat(64));var http=mock(CatalogSyncHttpClient.class);when(http.execute(eq(version),eq("ACTIVE"),eq(0),isNull())).thenReturn(bad);
        new CatalogPublicationWorker(publisher,http,proofs,json).poll();assertThat(state().get("state")).isEqualTo("ERROR");assertThat(state().get("active_generation_id")).isNull();assertThat(jdbc.queryForObject("SELECT error_code FROM catalog_sync_jobs WHERE state='FAILED'",String.class)).isEqualTo("SYNC_ACTIVE_PROOF_MISMATCH");
    }
    @Test @Transactional void rollbackUsesCurrentPointerAsCasAndPreservesImmutableLineageAndMappings() throws Exception {
        String old=readyGeneration();publishSyntheticFixture();String current=readyGeneration();publishSyntheticFixture();
        var original=jdbc.queryForMap("SELECT parent_id,manifest_hash,proof_json,fx_snapshot_id FROM catalog_generations WHERE id=?",id(old));var row=jdbc.queryForMap("SELECT m.job_public_id,m.sha256,g.proof_json FROM catalog_manifests m JOIN catalog_generations g ON g.id=m.generation_id WHERE g.id=?",id(old));var proof=json.readTree((String)row.get("proof_json"));var expected=proofs.verify(id(old),old,(String)row.get("job_public_id"),(String)row.get("sha256"),proof);
        assertThat(publisher.requestRollback(id(old),expected,proof)).isTrue();var read=publicationClaim();assertThat(read.previousVersion()).isEqualTo(current);publisher.observedPrevious(read);var post=publicationClaim();assertThat(json.readTree(publisher.activationBody(post)).path("expected_active_version").asString()).isEqualTo(current);publisher.acknowledged(post);publisher.finish(publicationClaim());
        assertThat(state().get("active_generation_id")).isEqualTo(id(old));assertThat(jdbc.queryForMap("SELECT parent_id,manifest_hash,proof_json,fx_snapshot_id FROM catalog_generations WHERE id=?",id(old))).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,id(current))).isEqualTo("RETIRED");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements",Long.class)).isZero();
    }
    @Test @Transactional void rollbackCannotBypassPendingCatalogWork() throws Exception {
        String old=readyGeneration();publishSyntheticFixture();readyGeneration();publishSyntheticFixture();String pending=readyGeneration();
        var row=jdbc.queryForMap("SELECT m.job_public_id,m.sha256,g.proof_json FROM catalog_manifests m JOIN catalog_generations g ON g.id=m.generation_id WHERE g.id=?",id(old));var proof=json.readTree((String)row.get("proof_json"));var expected=proofs.verify(id(old),old,(String)row.get("job_public_id"),(String)row.get("sha256"),proof);var before=state();
        assertThatThrownBy(()->publisher.requestRollback(id(old),expected,proof)).hasMessage("SYNC_ROLLBACK_PENDING_JOBS");assertThat(state()).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(pending))).isEqualTo("READY");
    }
    @Test @Transactional void unexpectedActiveFailsClosedAndControlRevisionPreventsLateCommit() throws Exception {
        String version=staged(1,0);freeze.freeze(version);var old=claim();jdbc.update("UPDATE publication_control SET revision=revision+1 WHERE id=1");assertThat(jobs.progress(old,"ACCEPTED")).isFalse();clock.advance(120);var current=claim();assertThat(jobs.progress(current,"ACTIVE")).isTrue();assertThat(state().get("state")).isEqualTo("ERROR");assertThat(state().get("active_generation_id")).isNull();assertThat(jobs.claimDue()).isEmpty();
    }
    @Test @Transactional void corruptStoredBytesAndPreparationDeadlineFailWithoutRemoteOrPublication() throws Exception {
        String version=staged(1,0);freeze.freeze(version);var c=claim();jdbc.update("UPDATE catalog_manifests SET body=? WHERE generation_id=?",new byte[]{'{','}'},id(version));assertThatThrownBy(()->jobs.requestBody(c)).hasMessage("SYNC_STORED_HASH_INVALID");assertThatThrownBy(()->freeze.freeze(version)).hasMessage("SYNC_STORED_HASH_INVALID");clock.advance(86400);assertThat(jobs.claimDue()).isEmpty();assertThat(jdbc.queryForObject("SELECT error_code FROM catalog_sync_jobs WHERE id=?",String.class,c.id())).isEqualTo("SYNC_PREPARATION_EXPIRED");assertThat(state().get("state")).isEqualTo("BOOTSTRAP");
    }
    @Test @Transactional void invalidUuidParentAndPermanentAuthDoNotPublish() throws Exception {
        assertThatThrownBy(()->freeze.freeze("1-1-1-1-1")).hasMessage("SYNC_UUID_INVALID");String version=staged(1,0);long parent=jdbc.queryForObject("SELECT generation_id FROM catalog_imports LIMIT 1",Long.class);jdbc.update("UPDATE catalog_generations SET parent_id=? WHERE public_id=?",parent,version);assertThatThrownBy(()->freeze.freeze(version)).hasMessage("SYNC_PARENT_MISMATCH");jdbc.update("UPDATE catalog_generations SET parent_id=NULL WHERE public_id=?",version);freeze.freeze(version);var c=claim();assertThat(jobs.fail(c,new CatalogSyncException("SYNC_AUTH_REJECTED"))).isTrue();assertThat(jobs.claimDue()).isEmpty();assertThat(state().get("state")).isEqualTo("BOOTSTRAP");
    }
    @Test @Transactional void backgroundPreparePreservesPreviousActiveSnapshotAndDisableOverlay() throws Exception {
        String old=staged(1,0);long oldId=id(old);
        // Explicit synthetic active fixture only in thesis_web_test; not a real AI proof.
        jdbc.update("UPDATE catalog_generations SET state='ACTIVE',manifest_hash=?,proof_json=JSON_OBJECT('fixture','STUB') WHERE id=?","f".repeat(64),oldId);jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,revision=revision+1 WHERE id=1",oldId);
        var before=state();String newer=staged(1,0);var receipt=freeze.freeze(newer);byte[] manifest=jdbc.queryForObject("SELECT body FROM catalog_manifests WHERE generation_id=?",byte[].class,id(newer));assertThat(json.readTree(manifest).path("parent_version").asString()).isEqualTo(old);
        toStatus();jobs.progress(claim(),"READY");assertThat(state()).isEqualTo(before);assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE id=?",String.class,oldId)).isEqualTo("ACTIVE");assertThat(receipt.productCount()).isEqualTo(2);
    }
    @Test void simultaneousClaimsHaveOneOwnerAndFreezeRollsBackAtomically() throws Exception {
        var before=jdbc.queryForMap("SELECT * FROM fx_fetch_control WHERE id=1");var publicationBefore=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM categories",Long.class)).isZero();String version=null;
        try{
            version=staged(1,0);String target=version;
            assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->{freeze.freeze(target);throw new IllegalStateException("outer rollback");})).hasMessage("outer rollback");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_manifests",Long.class)).isZero();assertThat(jdbc.queryForObject("SELECT state FROM catalog_generations WHERE public_id=?",String.class,version)).isEqualTo("STAGED");
            freeze.freeze(version);var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
            try{Callable<Optional<CatalogSyncJobs.Claim>> action=()->{start.await(10,TimeUnit.SECONDS);return jobs.claimDue();};var a=pool.submit(action);var b=pool.submit(action);start.countDown();assertThat(List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS)).stream().filter(Optional::isPresent).count()).isEqualTo(1);}finally{pool.shutdownNow();assertThat(pool.awaitTermination(20,TimeUnit.SECONDS)).isTrue();}
            clock.advance(120);var receipt=freeze.freeze(version);var calls=new ArrayList<String>();
            var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/",exchange->{
                // A separate transaction can obtain publication lock during HTTP: no network call holds it.
                new TransactionTemplate(transactions).execute(status->{jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);return null;});
                String path=exchange.getRequestURI().getPath();calls.add(exchange.getRequestMethod()+" "+path);byte[] sent=exchange.getRequestBody().readAllBytes();
                if(path.endsWith("/manifest"))assertThat(CatalogSourceReader.sha256(sent)).isEqualTo(receipt.manifestSha256());
                if(path.endsWith("/chunks/0"))assertThat(sent).isEqualTo(jdbc.queryForObject("SELECT body FROM catalog_chunks WHERE generation_id=? AND number=0",byte[].class,id(target)));
                String remote=exchange.getRequestMethod().equals("GET")?"READY":path.endsWith("/manifest")?"ACCEPTED":"PREPARING";
                byte[] response=json.writeValueAsBytes(Map.of("version",target,"job_id",receipt.jobId(),"manifest_sha256",receipt.manifestSha256(),"state",remote));
                exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,response.length);try(var output=exchange.getResponseBody()){output.write(response);}
            });server.start();
            try{
                var http=new CatalogSyncHttpClient("http://127.0.0.1:"+server.getAddress().getPort(),"X-Test-Service","synthetic-only");var worker=new CatalogSyncWorker(jobs,http,proofs);worker.poll();worker.poll();worker.poll();clock.advance(30);worker.poll();worker.poll();assertThat(calls).hasSize(4).noneMatch(path->path.contains("activate"));assertThat(jdbc.queryForObject("SELECT state FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(target))).isEqualTo("FAILED");assertThat(jdbc.queryForObject("SELECT error_code FROM catalog_sync_jobs WHERE generation_id=?",String.class,id(target))).isEqualTo("SYNC_PROOF_INVALID");assertThat(state().get("state")).isEqualTo("BOOTSTRAP");
                // Prepare only this captured synthetic fixture for a second scenario.
                // This is not a production retry/reset path.
                jdbc.update("UPDATE catalog_sync_jobs SET state='PREPARING',phase='STATUS',attempts=0,error_code=NULL,next_attempt_at=NULL WHERE generation_id=?",id(target));var c=claim();var proof=syntheticProof(target);jobs.ready(c,verified(c,proof),proof);
                var publicationPool=Executors.newFixedThreadPool(2);var release=new CountDownLatch(1);
                try{Callable<Optional<CatalogPublicationJobs.Claim>> action=()->{release.await(10,TimeUnit.SECONDS);return publisher.claimDue();};var a=publicationPool.submit(action);var b=publicationPool.submit(action);release.countDown();assertThat(List.of(a.get(20,TimeUnit.SECONDS),b.get(20,TimeUnit.SECONDS)).stream().filter(Optional::isPresent).count()).isEqualTo(1);}finally{publicationPool.shutdownNow();assertThat(publicationPool.awaitTermination(20,TimeUnit.SECONDS)).isTrue();}
                clock.advance(120);server.removeContext("/");calls.clear();var active=new java.util.concurrent.atomic.AtomicBoolean();
                server.createContext("/",exchange->{
                    // Independent MySQL lock acquisition proves HTTP holds no publication transaction.
                    new TransactionTemplate(transactions).execute(status->{jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);return null;});calls.add(exchange.getRequestMethod()+" "+exchange.getRequestURI().getPath());byte[] request=exchange.getRequestBody().readAllBytes();
                    if(exchange.getRequestMethod().equals("POST")){var command=json.readTree(request);assertThat(command.path("expected_active_version").isNull()).isTrue();assertThat(command.path("job_id").asString()).isEqualTo(receipt.jobId());active.set(true);exchange.sendResponseHeaders(503,-1);exchange.close();return;}
                    assertThat(request).isEmpty();byte[] response=json.writeValueAsBytes(active.get()?activeResponse(target):json.createObjectNode().putNull("active_version").putNull("manifest_sha256").putNull("fx_snapshot_id").putNull("proof").put("state","BOOTSTRAP").put("revision",0));exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,response.length);try(var output=exchange.getResponseBody()){output.write(response);}
                });
                var publishWorker=new CatalogPublicationWorker(publisher,http,proofs,json);publishWorker.poll();publishWorker.poll();assertThat(state().get("state")).isEqualTo("SWITCHING");clock.advance(5);publishWorker.poll();assertThat(state().get("state")).isEqualTo("AVAILABLE");assertThat(state().get("active_generation_id")).isEqualTo(id(target));assertThat(calls).containsExactly("GET /internal/catalog/active","POST /internal/catalog/generations/"+target+"/activate","GET /internal/catalog/active");
                String next=readyGeneration();var holdReadback=new java.util.concurrent.atomic.AtomicBoolean(true);active.set(false);server.removeContext("/");calls.clear();
                server.createContext("/",exchange->{
                    new TransactionTemplate(transactions).execute(status->{jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);return null;});calls.add(exchange.getRequestMethod()+" "+exchange.getRequestURI().getPath());byte[] request=exchange.getRequestBody().readAllBytes();
                    if(exchange.getRequestMethod().equals("POST")){assertThat(exchange.getRequestURI().getPath()).endsWith(next+"/activate");assertThat(json.readTree(request).path("expected_active_version").asString()).isEqualTo(target);active.set(true);exchange.sendResponseHeaders(503,-1);exchange.close();return;}
                    if(active.get()&&holdReadback.get()){exchange.sendResponseHeaders(503,-1);exchange.close();return;}
                    byte[] response=json.writeValueAsBytes(activeResponse(active.get()?next:target));exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,response.length);try(var output=exchange.getResponseBody()){output.write(response);}
                });
                CatalogPublicationProcessProbe.run(json,jdbc,"http://127.0.0.1:"+server.getAddress().getPort(),id(next),active::get,()->holdReadback.set(false));
                assertThat(calls.stream().filter(path->path.startsWith("POST")).count()).isEqualTo(1);assertThat(state().get("active_generation_id")).isEqualTo(id(next));
            }finally{server.stop(0);}
        }finally{
            // Only this fixture runs outside rollback. Test DB was proven empty, IDs selected by its source prefix.
            var productIds=new ArrayList<Long>();var generationIds=new HashSet<Long>();var categoryIds=new HashSet<Long>();
            for(String productId:fixtureProductIds){var found=jdbc.queryForList("SELECT id FROM products WHERE product_id=?",Long.class,productId);productIds.addAll(found);for(long p:found){generationIds.addAll(jdbc.queryForList("SELECT generation_id FROM generation_products WHERE product_id=?",Long.class,p));categoryIds.addAll(jdbc.queryForList("SELECT category_id FROM product_revisions WHERE product_id=?",Long.class,p));}}
            for(long c:List.copyOf(categoryIds)){var parents=jdbc.queryForList("SELECT parent_id FROM categories WHERE id=? AND parent_id IS NOT NULL",Long.class,c);categoryIds.addAll(parents);}
            jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",publicationBefore.get("state"),publicationBefore.get("active_generation_id"),publicationBefore.get("switching_job_id"),publicationBefore.get("revision"));
            jdbc.update("UPDATE fx_fetch_control SET last_generation_id=NULL,last_snapshot_id=NULL WHERE id=1");
            for(long g:generationIds.stream().sorted(Comparator.reverseOrder()).toList()){jdbc.update("DELETE FROM catalog_chunks WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_manifests WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_products WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_imports WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_generations WHERE id=?",g);}
            for(long p:productIds){jdbc.update("DELETE FROM inventory WHERE product_id=?",p);jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",p);jdbc.update("DELETE FROM product_media WHERE revision_id IN (SELECT id FROM product_revisions WHERE product_id=?)",p);jdbc.update("DELETE FROM product_revisions WHERE product_id=?",p);jdbc.update("DELETE FROM products WHERE id=?",p);}
            // Only captured fixture category IDs (leaf then root) and its exact random response hash.
            for(long c:categoryIds.stream().sorted(Comparator.reverseOrder()).toList())jdbc.update("DELETE FROM categories WHERE id=?",c);
            for(String hash:fixtureFxHashes)jdbc.update("DELETE FROM fx_snapshots WHERE response_hash=?",hash);
            jdbc.update("UPDATE fx_fetch_control SET state=?,revision=?,lease_owner=?,lease_until=?,last_attempt_at=?,next_attempt_at=?,failure_count=?,error_code=?,last_snapshot_id=?,stage_pending=?,last_generation_id=? WHERE id=1",before.get("state"),before.get("revision"),before.get("lease_owner"),before.get("lease_until"),before.get("last_attempt_at"),before.get("next_attempt_at"),before.get("failure_count"),before.get("error_code"),before.get("last_snapshot_id"),before.get("stage_pending"),before.get("last_generation_id"));
        }
    }
}
