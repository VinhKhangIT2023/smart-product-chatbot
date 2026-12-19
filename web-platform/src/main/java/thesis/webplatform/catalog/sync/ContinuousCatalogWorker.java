package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import thesis.webplatform.pricing.*;

/** Completes the missing automatic stage -> frozen queue bridge.
 * Existing sync/publication workers retain FIFO, proof, fencing and recovery.
 */
@Configuration(proxyBeanMethods=false)
@EnableScheduling
@ConditionalOnProperty(name="thesis.catalog.continuous-enabled",havingValue="true")
public class ContinuousCatalogWorker {
    private static final Logger LOG=LoggerFactory.getLogger(ContinuousCatalogWorker.class);
    private final FxSnapshotService snapshots;
    private final FxHttpClient http;
    private final CatalogFreezeService freeze;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ExpiredFxCatalogJobs expired;
    private final CatalogSyncHttpClient ai;
    public ContinuousCatalogWorker(FxSnapshotService snapshots,FxHttpClient http,CatalogFreezeService freeze,JdbcTemplate jdbc,
                                   Clock clock,ExpiredFxCatalogJobs expired,Optional<CatalogSyncHttpClient> ai){
        this.snapshots=snapshots;this.http=http;this.freeze=freeze;this.jdbc=jdbc;this.clock=clock;
        this.expired=expired;this.ai=ai.orElse(null);
    }
    @Scheduled(fixedDelay=60000,initialDelay=0)
    public void poll(){
        try{
            resumeFailedFx();
            var claim=snapshots.claimDue();
            if(claim.isPresent()){
                try{snapshots.accept(claim.get(),http.fetch());}
                catch(FxException failure){snapshots.fail(claim.get(),failure.code());LOG.warn("Automatic FX update failed: {}",failure.code());}
            }
            supersedeExpiredFx();
            // A valid older publication remains usable while preparing. Never
            // manufacture sellable USD mappings from an expired source rate.
            var updated=jdbc.query("SELECT f.source_updated_at FROM fx_fetch_control c JOIN fx_snapshots f ON f.id=c.last_snapshot_id WHERE c.id=1 AND f.state='VALIDATED'",(r,n)->r.getObject(1,LocalDateTime.class));
            if(!updated.isEmpty()&&VndPricing.age(updated.get(0).toInstant(ZoneOffset.UTC),clock.instant())!=VndPricing.FxAge.UNAVAILABLE)snapshots.stageLatest();
            freezeNext();
        }catch(CatalogSyncException failure){LOG.warn("Automatic catalog preparation stopped: {}",failure.code());}
        catch(Exception failure){LOG.warn("Automatic catalog dependency unavailable; retained state will be checked on next poll.");}
    }
    private void resumeFailedFx(){
        if(ai==null)return;
        var candidate=expired.retryCandidate();
        if(candidate.isEmpty())return;
        var job=candidate.get();
        var failed=ai.execute(job.version(),"STATUS",0,null);
        CatalogSyncHttpClient.validateStatus(failed,job.version(),job.job(),job.manifest());
        if(!"FAILED".equals(failed.path("state").asString())
                ||!failed.path("retryable_preparation").isBoolean()
                ||!failed.path("retryable_preparation").asBoolean())return;
        verifyActive(job);
        if(expired.resume(job))LOG.info("FX catalog resumes from uploaded chunks: version={}",job.version());
    }
    private void supersedeExpiredFx(){
        if(ai==null)return;
        var candidate=expired.candidate();
        if(candidate.isEmpty())return;
        var job=candidate.get();
        var failed=ai.execute(job.version(),"STATUS",0,null);
        CatalogSyncHttpClient.validateStatus(failed,job.version(),job.job(),job.manifest());
        if(!"FAILED".equals(failed.path("state").asString()))return;
        verifyActive(job);
        if(expired.supersede(job))LOG.info("Failed FX catalog job superseded: version={}",job.version());
    }
    private void verifyActive(ExpiredFxCatalogJobs.Candidate job){
        var active=ai.execute(UUID.randomUUID().toString(),"ACTIVE",0,null);
        CatalogSyncHttpClient.validateActive(active);
        if(!job.activeVersion().equals(active.path("active_version").asString())
                ||!job.activeManifest().equals(active.path("manifest_sha256").asString()))
            throw new CatalogSyncException("SYNC_FX_REPLACEMENT_ACTIVE_MISMATCH");
    }
    void freezeNext(){
        // Resume a committed stage after a crash before freeze/job creation.
        // Do not jump past a pending/failed FIFO job, or freeze a child before
        // its parent is active. freeze() rechecks this under the writer lock.
        var candidates=jdbc.queryForList("SELECT g.public_id FROM catalog_generations g JOIN publication_control pc ON pc.id=1 LEFT JOIN catalog_sync_jobs j ON j.generation_id=g.id LEFT JOIN catalog_manifests m ON m.generation_id=g.id WHERE pc.state IN ('BOOTSTRAP','AVAILABLE') AND g.state='STAGED' AND g.parent_id <=> pc.active_generation_id AND m.generation_id IS NULL AND (j.id=(SELECT MIN(id) FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED')) OR (j.id IS NULL AND NOT EXISTS(SELECT 1 FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED')))) ORDER BY g.id LIMIT 1",String.class);
        if(!candidates.isEmpty()){
            var receipt=freeze.freeze(candidates.get(0));
            LOG.info("Automatic catalog frozen: version={}, products={}, outcome={}",receipt.generationId(),receipt.productCount(),receipt.outcome());
        }
    }
}
