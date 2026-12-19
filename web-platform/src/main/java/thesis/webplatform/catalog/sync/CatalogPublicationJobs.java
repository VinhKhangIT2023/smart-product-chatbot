package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.*;

/** Owns the short web-side switch transactions. No method performs HTTP. */
@Service
public class CatalogPublicationJobs {
    public record Claim(long id,long generationId,String version,String job,String hash,String owner,long revision,long controlRevision,
                        Long previousId,String previousVersion,String previousHash,String previousProof,String proof,String action) {}
    private final JdbcTemplate jdbc;private final Clock clock;private final ObjectMapper json;
    public CatalogPublicationJobs(JdbcTemplate jdbc,Clock clock,ObjectMapper json){this.jdbc=jdbc;this.clock=clock;this.json=json;}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private Map<String,Object> control(){return jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1 FOR UPDATE");}
    private static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    private static boolean flag(Map<String,Object> row,String key){var value=row.get(key);return Boolean.TRUE.equals(value)||value instanceof Number n&&n.intValue()!=0;}
    private Map<String,Object> job(long id){return jdbc.queryForMap("SELECT j.*,g.public_id version,g.parent_id,g.manifest_hash,g.proof_json FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE j.id=? FOR UPDATE",id);}
    private boolean drain(Long generation){return generation==null||jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE requested_generation_id=? AND status='PROCESSING'",Long.class,generation)==0;}
    private LocalDateTime time(long id,String column){return jdbc.queryForObject("SELECT "+column+" FROM catalog_sync_jobs WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class),id);}
    @Transactional
    public Optional<Claim> claimDue(){
        var p=control();String state=(String)p.get("state");
        if(!List.of("BOOTSTRAP","AVAILABLE","SWITCHING").contains(state))return Optional.empty();
        long id;
        if(state.equals("SWITCHING"))id=number(p,"switching_job_id");
        else{
            var rows=jdbc.queryForList("SELECT id,state FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED') ORDER BY id LIMIT 1 FOR UPDATE");
            if(rows.isEmpty()||!"READY".equals(rows.get(0).get("state")))return Optional.empty();
            id=number(rows.get(0),"id");var j=job(id);
            if(!Objects.equals(p.get("active_generation_id"),j.get("parent_id"))){stopJob(id,"SYNC_PARENT_MISMATCH");return Optional.empty();}
            if(j.get("proof_json")==null||j.get("manifest_hash")==null){stopJob(id,"SYNC_PROOF_MISSING");return Optional.empty();}
            jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=?,revision=revision+1 WHERE id=1",id);
            jdbc.update("UPDATE catalog_sync_jobs SET state='SWITCHING',activation_requested=TRUE,next_attempt_at=NULL,revision=revision+1,updated_at=? WHERE id=?",now(),id);
            p=control();
        }
        var j=job(id);if(!"SWITCHING".equals(j.get("state")))throw new CatalogSyncException("SYNC_SWITCH_JOB_INVALID");
        var lease=time(id,"lease_until");var due=time(id,"next_attempt_at");var now=now();
        if(lease!=null&&lease.isAfter(now)||due!=null&&due.isAfter(now))return Optional.empty();
        Long previous=(Long)p.get("active_generation_id");
        // Even expired PROCESSING rows must first become UNKNOWN via chat recovery.
        if(!drain(previous)){jdbc.update("UPDATE catalog_sync_jobs SET next_attempt_at=?,updated_at=? WHERE id=?",now.plusSeconds(5),now,id);return Optional.empty();}
        var old=previous==null?null:jdbc.queryForMap("SELECT public_id,manifest_hash,proof_json FROM catalog_generations WHERE id=?",previous);
        String action=flag(j,"activation_requested")?"ACTIVE":"ACTIVATE",owner=UUID.randomUUID().toString();long revision=number(j,"revision")+1;
        // This bit is written before POST, including the crash-before-send window.
        jdbc.update("UPDATE catalog_sync_jobs SET activation_requested=TRUE,lease_owner=?,lease_until=?,revision=?,publication_revision=?,updated_at=? WHERE id=?",owner,now.plusSeconds(120),revision,number(p,"revision"),now,id);
        return Optional.of(new Claim(id,number(j,"generation_id"),(String)j.get("version"),(String)j.get("public_id"),(String)j.get("manifest_hash"),owner,revision,number(p,"revision"),previous,
                old==null?null:(String)old.get("public_id"),old==null?null:(String)old.get("manifest_hash"),old==null?null:(String)old.get("proof_json"),(String)j.get("proof_json"),action));
    }
    private Map<String,Object> current(Claim c){
        var p=control();var j=job(c.id());var lease=time(c.id(),"lease_until");
        if(!"SWITCHING".equals(p.get("state"))||!Objects.equals(p.get("switching_job_id"),c.id())||number(p,"revision")!=c.controlRevision()
                ||!Objects.equals(p.get("active_generation_id"),c.previousId())||!"SWITCHING".equals(j.get("state"))||!Objects.equals(j.get("lease_owner"),c.owner())
                ||number(j,"revision")!=c.revision()||number(j,"publication_revision")!=c.controlRevision()||lease==null||!lease.isAfter(now())
                ||number(j,"generation_id")!=c.generationId()||!c.version().equals(j.get("version"))||!c.job().equals(j.get("public_id"))||!c.hash().equals(j.get("manifest_hash"))||!c.proof().equals(j.get("proof_json")))return null;
        return j;
    }
    public byte[] activationBody(Claim c){
        if(!c.action().equals("ACTIVATE"))throw new CatalogSyncException("SYNC_PHASE_INVALID");
        var body=json.createObjectNode().put("job_id",c.job()).put("manifest_sha256",c.hash()).put("expected_active_version",c.previousVersion());return json.writeValueAsBytes(body);
    }
    /** Operator-only entry, with a freshly verified remote proof. No automatic rollback. */
    @Transactional
    public boolean requestRollback(long generation,CatalogProofVerifier.Expected expected,JsonNode proof){
        CatalogProofVerifier.verify(expected,proof);var p=control();
        if(!"AVAILABLE".equals(p.get("state"))||Objects.equals(p.get("active_generation_id"),generation))throw new CatalogSyncException("SYNC_ROLLBACK_NOT_STABLE");
        if(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED')",Long.class)!=0)throw new CatalogSyncException("SYNC_ROLLBACK_PENDING_JOBS");
        var rows=jdbc.queryForList("SELECT j.id,j.public_id,j.state,g.public_id version,g.state generation_state,g.manifest_hash,g.proof_json FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE g.id=? FOR UPDATE",generation);
        if(rows.size()!=1)throw new CatalogSyncException("SYNC_ROLLBACK_TARGET_INVALID");var row=rows.get(0);
        if(!"DONE".equals(row.get("state"))||!"RETIRED".equals(row.get("generation_state"))||!expected.version().equals(row.get("version"))||!expected.job().equals(row.get("public_id"))||!expected.manifestHash().equals(row.get("manifest_hash"))
                ||row.get("proof_json")==null||!json.readTree((String)row.get("proof_json")).equals(json.readTree(json.writeValueAsString(proof))))throw new CatalogSyncException("SYNC_ROLLBACK_TARGET_INVALID");
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM generation_products gp JOIN products p ON p.id=gp.product_id
                               WHERE gp.generation_id=? AND p.archived_at IS NOT NULL)
                    OR EXISTS (SELECT 1 FROM generation_categories gc JOIN categories c ON c.id=gc.category_id
                               WHERE gc.generation_id=? AND c.archived_at IS NOT NULL)
                """, Boolean.class, generation, generation))) throw new CatalogSyncException("SYNC_ROLLBACK_ARCHIVED_ITEMS");
        long id=number(row,"id");
        jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=?,revision=revision+1 WHERE id=1",id);
        jdbc.update("UPDATE catalog_sync_jobs SET state='SWITCHING',activation_requested=TRUE,attempts=0,error_code=NULL,next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",now(),id);return true;
    }
    @Transactional
    public boolean observedPrevious(Claim c){
        if(!c.action().equals("ACTIVE"))throw new CatalogSyncException("SYNC_PHASE_INVALID");var j=current(c);if(j==null)return false;
        if(((Number)j.get("attempts")).intValue()>=5){stopJob(c.id(),"SYNC_ACTIVATION_NOT_CONFIRMED");jdbc.update("UPDATE publication_control SET state='ERROR',revision=revision+1 WHERE id=1");return true;}
        release(c,false,null,now());return true;
    }
    @Transactional
    public boolean acknowledged(Claim c){
        if(!c.action().equals("ACTIVATE"))throw new CatalogSyncException("SYNC_PHASE_INVALID");if(current(c)==null)return false;
        release(c,true,null,now());jdbc.update("UPDATE catalog_sync_jobs SET attempts=attempts+1 WHERE id=?",c.id());return true;
    }
    @Transactional
    public boolean finish(Claim c){
        if(!c.action().equals("ACTIVE"))throw new CatalogSyncException("SYNC_PHASE_INVALID");if(current(c)==null||!drain(c.previousId()))return false;
        if(c.previousId()!=null&&!c.previousId().equals(c.generationId()))jdbc.update("UPDATE catalog_generations SET state='RETIRED' WHERE id=?",c.previousId());
        jdbc.update("UPDATE catalog_generations SET state='ACTIVE',activated_at=? WHERE id=?",now(),c.generationId());
        // Generation owns its immutable FX pointer; no independent global FX value.
        jdbc.update("UPDATE categories c JOIN generation_categories gc ON gc.category_id=c.id SET c.state='ACTIVE' WHERE gc.generation_id=? AND c.archived_at IS NULL",c.generationId());
        jdbc.update("UPDATE media_assets a JOIN product_media pm ON pm.asset_id=a.id JOIN generation_products gp ON gp.revision_id=pm.revision_id SET a.state='AVAILABLE' WHERE gp.generation_id=? AND a.state='STAGED'",c.generationId());
        jdbc.update("UPDATE catalog_sync_jobs SET state='DONE',attempts=0,error_code=NULL,next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",now(),c.id());
        jdbc.update("UPDATE publication_control SET active_generation_id=?,state='AVAILABLE',switching_job_id=NULL,revision=revision+1 WHERE id=1",c.generationId());return true;
    }
    @Transactional
    public boolean fail(Claim c,CatalogSyncException failure){
        var j=current(c);if(j==null)return false;int attempts=((Number)j.get("attempts")).intValue()+1;
        String code=failure.code().matches("SYNC_[A-Z_]{1,58}")?failure.code():"SYNC_PUBLICATION_FAILED";
        if(!failure.retryable()||attempts>=5){stopJob(c.id(),code);jdbc.update("UPDATE publication_control SET state='ERROR',revision=revision+1 WHERE id=1");}
        else{
            // A possibly dispatched POST is never blindly repeated: GET is next.
            release(c,true,code,now().plusSeconds(new long[]{5,15,60,300}[attempts-1]));
        }
        jdbc.update("UPDATE catalog_sync_jobs SET attempts=? WHERE id=?",attempts,c.id());return true;
    }
    private void release(Claim c,boolean requested,String error,LocalDateTime due){jdbc.update("UPDATE catalog_sync_jobs SET activation_requested=?,error_code=?,next_attempt_at=?,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",requested,error,due,now(),c.id());}
    private void stopJob(long id,String code){jdbc.update("UPDATE catalog_sync_jobs SET state='FAILED',error_code=?,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",code,now(),id);}
}
