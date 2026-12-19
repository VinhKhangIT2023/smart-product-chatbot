package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.pricing.VndPricing;

@Service
public class ExpiredFxCatalogJobs {
    public record Candidate(long id, long generation, long revision, long publicationRevision, long fxRevision,
                     String version, String job, String manifest, String activeVersion, String activeManifest,
                     LocalDateTime newSource) {}

    private static final String FAILED_FX_JOB = """
        SELECT j.id,g.id,j.revision,p.revision,c.revision,g.public_id,j.public_id,g.manifest_hash,
               active.public_id,active.manifest_hash,new_fx.source_updated_at
        FROM publication_control p
        JOIN catalog_generations active ON active.id=p.active_generation_id
        JOIN fx_fetch_control c ON c.id=1
        JOIN catalog_generations g ON g.id=c.last_generation_id AND g.parent_id=active.id
        JOIN catalog_sync_jobs j ON j.generation_id=g.id
        JOIN fx_snapshots old_fx ON old_fx.id=g.fx_snapshot_id
        JOIN fx_snapshots new_fx ON new_fx.id=c.last_snapshot_id
        WHERE p.id=1 AND p.state='AVAILABLE' AND p.switching_job_id IS NULL
          AND active.state='ACTIVE' AND g.state='PREPARING' AND g.activated_at IS NULL AND g.proof_json IS NULL
          AND g.manifest_hash IS NOT NULL
          AND j.state='FAILED' AND j.phase='STATUS' AND j.error_code IN ('SYNC_REMOTE_FAILED','SYNC_PREPARATION_EXPIRED')
          AND j.activation_requested=FALSE AND j.lease_owner IS NULL AND j.lease_until IS NULL
          AND old_fx.state='VALIDATED' AND new_fx.state='VALIDATED'
          AND NOT EXISTS (SELECT 1 FROM catalog_generations child WHERE child.parent_id=g.id)
          AND NOT EXISTS (SELECT 1 FROM catalog_sync_jobs other
                          WHERE other.id<>j.id AND other.state NOT IN ('DONE','SUPERSEDED'))
        """;
    private static final String REPLACEMENT = """
        AND c.state='IDLE' AND c.stage_pending=TRUE AND c.error_code IS NULL
        AND new_fx.source_updated_at>old_fx.source_updated_at
        """;
    private static final String RETRY = """
        AND j.preparation_deadline_at>?
        AND j.error_code='SYNC_REMOTE_FAILED'
        AND c.state='IDLE' AND c.stage_pending=FALSE AND g.fx_snapshot_id=c.last_snapshot_id
        AND j.next_chunk=(SELECT m.chunk_count FROM catalog_manifests m WHERE m.generation_id=g.id)
        AND old_fx.source_updated_at>(SELECT f.source_updated_at FROM fx_snapshots f WHERE f.id=active.fx_snapshot_id)
        """;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public ExpiredFxCatalogJobs(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Optional<Candidate> candidate() {
        return candidate(REPLACEMENT,false);
    }

    public Optional<Candidate> retryCandidate() {
        return candidate(RETRY,false,now());
    }

    private Optional<Candidate> candidate(String condition,boolean lock,Object... parameters) {
        var rows = jdbc.query(FAILED_FX_JOB + condition + (lock ? " FOR UPDATE" : ""), (r, n) -> new Candidate(
                r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5),
                r.getString(6), r.getString(7), r.getString(8), r.getString(9), r.getString(10),
                r.getObject(11, LocalDateTime.class)), parameters);
        return rows.stream().filter(row -> VndPricing.age(row.newSource().toInstant(ZoneOffset.UTC),
                clock.instant()) != VndPricing.FxAge.UNAVAILABLE).findFirst();
    }

    @Transactional
    public boolean supersede(Candidate observed) {
        // Take the same locks in the same order as FX staging and catalog writers.
        lockControls();
        // A locking read observes the current rows even under MySQL REPEATABLE READ.
        if (!Objects.equals(candidate(REPLACEMENT,true).orElse(null), observed)) return false;
        jdbc.update("UPDATE catalog_sync_jobs SET state='SUPERSEDED',revision=revision+1,updated_at=? WHERE id=?",
                now(), observed.id());
        jdbc.update("UPDATE catalog_generations SET state='FAILED' WHERE id=?", observed.generation());
        // Keep stage_pending set. The normal staging worker can resume after a crash here.
        return true;
    }

    @Transactional
    public boolean resume(Candidate observed) {
        lockControls();
        if (!Objects.equals(candidate(RETRY,true,now()).orElse(null), observed)) return false;
        jdbc.update("UPDATE catalog_sync_jobs SET state='RETRY',phase='PREPARE',attempts=0,error_code=NULL,"
                        +"next_attempt_at=?,revision=revision+1,updated_at=? WHERE id=?",
                now(),now(),observed.id());
        return true;
    }

    private void lockControls() {
        jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE", Long.class);
        jdbc.queryForObject("SELECT revision FROM fx_fetch_control WHERE id=1 FOR UPDATE", Long.class);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
