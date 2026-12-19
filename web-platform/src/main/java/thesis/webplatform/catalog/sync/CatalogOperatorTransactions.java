package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

/** Short operator transactions only; remote reads and frozen-byte verification stay outside. */
@Service
public class CatalogOperatorTransactions {
    public record Identity(String version,String job,String hash,long controlRevision,long jobRevision) {}
    public record Generation(long id,String version,String job,String hash,String proof) {}
    public record Observation(Identity identity,long jobId,String publication,String jobState,String phase,
                              Generation target,Generation previous,LocalDateTime deadline) {}
    public record Published(long revision,Generation generation) {}
    private final JdbcTemplate jdbc;private final Clock clock;
    public CatalogOperatorTransactions(JdbcTemplate jdbc,Clock clock){this.jdbc=jdbc;this.clock=clock;}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    private static void require(boolean condition,String code){if(!condition)throw new CatalogSyncException(code);}
    private Map<String,Object> control(boolean lock){return jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1"+(lock?" FOR UPDATE":""));}
    private Map<String,Object> first(boolean lock){
        var rows=jdbc.queryForList("SELECT j.*,g.public_id version,g.manifest_hash,g.proof_json,g.parent_id FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE j.state NOT IN ('DONE','SUPERSEDED') ORDER BY j.id LIMIT 1"+(lock?" FOR UPDATE":""));
        require(!rows.isEmpty(),"SYNC_OPERATOR_NO_PENDING_JOB");return rows.get(0);
    }
    private Generation generation(long id){
        var r=jdbc.queryForMap("SELECT g.id,g.public_id version,g.manifest_hash,g.proof_json,j.public_id job FROM catalog_generations g JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE g.id=?",id);
        return new Generation(id,(String)r.get("version"),(String)r.get("job"),(String)r.get("manifest_hash"),(String)r.get("proof_json"));
    }
    private Observation inspect(Identity expected,boolean recovery,boolean lock){
        var p=control(lock);var j=first(lock);
        require(expected.controlRevision()==number(p,"revision")&&expected.jobRevision()==number(j,"revision"),"SYNC_OPERATOR_STALE_REVISION");
        require(expected.version().equals(j.get("version"))&&expected.job().equals(j.get("public_id"))&&expected.hash().equals(j.get("manifest_hash")),"SYNC_OPERATOR_IDENTITY_MISMATCH");
        require("FAILED".equals(j.get("state")),"SYNC_OPERATOR_REQUIRES_FAILED_JOB");
        var lease=(LocalDateTime)j.get("lease_until");require(lease==null||!lease.isAfter(now()),"SYNC_OPERATOR_LIVE_LEASE");
        if(recovery){
            require("ERROR".equals(p.get("state"))&&Objects.equals(p.get("switching_job_id"),j.get("id")),"SYNC_OPERATOR_ERROR_NOT_RECONCILABLE");
            require(j.get("proof_json")!=null&&Boolean.TRUE.equals(j.get("activation_requested")),"SYNC_OPERATOR_ERROR_NOT_RECONCILABLE");
            require(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)==0,"SYNC_OPERATOR_CHAT_NOT_DRAINED");
        }else{
            require(List.of("BOOTSTRAP","AVAILABLE").contains(p.get("state"))&&p.get("switching_job_id")==null,"SYNC_OPERATOR_PUBLICATION_NOT_STABLE");
            require(Objects.equals(j.get("parent_id"),p.get("active_generation_id")),"SYNC_PARENT_MISMATCH");
            require(!Boolean.TRUE.equals(j.get("activation_requested"))&&List.of("MANIFEST","CHUNKS","PREPARE","STATUS","WAIT_PROOF").contains(j.get("phase")),"SYNC_OPERATOR_RETRY_NOT_PREPARATION");
            var deadline=(LocalDateTime)j.get("preparation_deadline_at");require(deadline==null||now().isBefore(deadline),"SYNC_OPERATOR_DEADLINE_EXPIRED");
        }
        Long previous=(Long)p.get("active_generation_id");
        return new Observation(expected,number(j,"id"),(String)p.get("state"),(String)j.get("state"),(String)j.get("phase"),generation(number(j,"generation_id")),previous==null?null:generation(previous),(LocalDateTime)j.get("preparation_deadline_at"));
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Observation observe(Identity identity,boolean recovery){return inspect(identity,recovery,false);}
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Published observePublished(){
        var p=control(false);require("AVAILABLE".equals(p.get("state"))&&p.get("active_generation_id")!=null&&p.get("switching_job_id")==null,"SYNC_OPERATOR_PUBLICATION_NOT_AVAILABLE");
        long id=number(p,"active_generation_id");
        var state=jdbc.queryForMap("SELECT g.state generation_state,j.state job_state FROM catalog_generations g JOIN catalog_sync_jobs j ON j.generation_id=g.id WHERE g.id=?",id);
        require("ACTIVE".equals(state.get("generation_state"))&&"DONE".equals(state.get("job_state")),"SYNC_OPERATOR_PUBLICATION_NOT_AVAILABLE");
        return new Published(number(p,"revision"),generation(id));
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public void validatePublished(Published expected){require(expected.equals(observePublished()),"SYNC_OPERATOR_STALE_OBSERVATION");}
    @Transactional
    public void resumeError(Observation observed){
        var current=inspect(observed.identity(),true,true);
        require(current.equals(observed),"SYNC_OPERATOR_STALE_OBSERVATION");
        // A new explicit operator attempt starts a bounded retry cycle; never extends preparation deadline.
        jdbc.update("UPDATE catalog_sync_jobs SET state='SWITCHING',activation_requested=TRUE,attempts=0,error_code=NULL,next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",now(),current.jobId());
        jdbc.update("UPDATE publication_control SET state='SWITCHING',revision=revision+1 WHERE id=1");
    }
    @Transactional
    public void retryPreparation(Observation observed){
        var current=inspect(observed.identity(),false,true);require(current.equals(observed),"SYNC_OPERATOR_STALE_OBSERVATION");
        String phase=current.phase().equals("WAIT_PROOF")?"STATUS":current.phase();
        jdbc.update("UPDATE catalog_sync_jobs SET state='RETRY',phase=?,attempts=0,error_code=NULL,next_attempt_at=?,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",phase,now(),now(),current.jobId());
    }
}
