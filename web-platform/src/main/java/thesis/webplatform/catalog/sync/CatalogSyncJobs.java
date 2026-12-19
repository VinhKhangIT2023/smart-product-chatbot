package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;
import thesis.webplatform.catalog.CatalogSourceReader;

@Service
public class CatalogSyncJobs {
    public record Claim(long id,long generationId,String version,String jobId,String owner,long revision,long publicationRevision,String phase,int chunk,String manifestHash,int chunkCount){}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ObjectMapper json;
    private final boolean serialLive;
    public CatalogSyncJobs(JdbcTemplate jdbc,Clock clock,ObjectMapper json){this(jdbc,clock,json,"CPU_SYNTHETIC");}
    @Autowired
    public CatalogSyncJobs(JdbcTemplate jdbc,Clock clock,ObjectMapper json,
            @Value("${thesis.ai.v2.composition:CPU_SYNTHETIC}") String composition){
        this.jdbc=jdbc;this.clock=clock;this.json=json;this.serialLive="BGE_SERIAL_LIVE".equals(composition);
    }
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private Map<String,Object> publication(){return jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1 FOR UPDATE");}
    @Transactional
    public Optional<Claim> claimDue(){
        var p=publication();if(!List.of("BOOTSTRAP","AVAILABLE").contains(p.get("state")))return Optional.empty();
        // The earliest unresolved job blocks followers, including permanent failure and unverified READY.
        var rows=jdbc.queryForList("SELECT j.*,g.public_id version,g.parent_id,m.sha256,m.chunk_count,m.frozen_at FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id LEFT JOIN catalog_manifests m ON m.generation_id=g.id WHERE j.state NOT IN ('DONE','SUPERSEDED') ORDER BY j.id LIMIT 1 FOR UPDATE");
        if(rows.isEmpty())return Optional.empty();var j=rows.get(0);long id=((Number)j.get("id")).longValue();LocalDateTime now=now();
        if(j.get("sha256")==null)return Optional.empty();
        if(List.of("FAILED","READY","SWITCHING").contains(j.get("state")))return Optional.empty();
        LocalDateTime lease=time(id,"lease_until"),due=time(id,"next_attempt_at");
        if(lease!=null&&lease.isAfter(now)||due!=null&&due.isAfter(now))return Optional.empty();
        if(!Objects.equals(j.get("parent_id"),p.get("active_generation_id"))){stop(id,"SYNC_PARENT_MISMATCH",now);return Optional.empty();}
        LocalDateTime deadline=time(id,"preparation_deadline_at");
        if(deadline!=null&&!now.isBefore(deadline)){stop(id,"SYNC_PREPARATION_EXPIRED",now);return Optional.empty();}
        String owner=UUID.randomUUID().toString(),phase=(String)j.get("phase");long revision=((Number)j.get("revision")).longValue()+1,pub=((Number)p.get("revision")).longValue();
        // Resume historical parked jobs by fetching a fresh authenticated status/proof.
        if(phase.equals("WAIT_PROOF"))phase="STATUS";
        // The publication lock also serializes new chat claims. PREPARE is
        // already visible as an admission barrier before this HTTP claim.
        if(serialLive&&phase.equals("PREPARE")&&jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)>0)return Optional.empty();
        jdbc.update("UPDATE catalog_sync_jobs SET state=?,phase=?,lease_owner=?,lease_until=?,revision=?,publication_revision=?,updated_at=?,preparation_deadline_at=COALESCE(preparation_deadline_at,?) WHERE id=?",phase.equals("STATUS")?"PREPARING":"UPLOADING",phase,owner,now.plusSeconds(120),revision,pub,now,now.plusHours(24),id);
        return Optional.of(new Claim(id,((Number)j.get("generation_id")).longValue(),(String)j.get("version"),(String)j.get("public_id"),owner,revision,pub,phase,((Number)j.get("next_chunk")).intValue(),(String)j.get("sha256"),((Number)j.get("chunk_count")).intValue()));
    }
    @Transactional
    public boolean ready(Claim c,CatalogProofVerifier.Expected expected,JsonNode proof){
        if(!c.phase().equals("STATUS")||!c.version().equals(expected.version())||!c.jobId().equals(expected.job())||!c.manifestHash().equals(expected.manifestHash()))throw new CatalogSyncException("SYNC_PROOF_FROZEN_IDENTITY_MISMATCH");
        // Recheck the inexpensive envelope; full frozen-byte recomputation occurs
        // outside this write transaction, before the lease/control fences below.
        CatalogProofVerifier.verify(expected,proof);
        if(current(c)==null)return false;
        jdbc.update("UPDATE catalog_generations SET state='READY',proof_json=?,prepared_at=? WHERE id=?",json.writeValueAsString(proof),now(),c.generationId());
        jdbc.update("UPDATE catalog_sync_jobs SET state='READY',phase='WAIT_PROOF',attempts=0,error_code=NULL,next_attempt_at=NULL,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",now(),c.id());
        return true;
    }
    @Transactional(readOnly=true)
    public byte[] requestBody(Claim c){
        if(c.phase().equals("STATUS"))return null;
        if(c.phase().equals("PREPARE"))return json.writeValueAsBytes(Map.of("job_id",c.jobId(),"manifest_sha256",c.manifestHash()));
        var row=c.phase().equals("MANIFEST")?jdbc.queryForMap("SELECT body,sha256 FROM catalog_manifests WHERE generation_id=?",c.generationId()):jdbc.queryForMap("SELECT body,sha256 FROM catalog_chunks WHERE generation_id=? AND number=?",c.generationId(),c.chunk());
        byte[] body=(byte[])row.get("body");if(!CatalogSourceReader.sha256(body).equals(row.get("sha256"))||c.phase().equals("MANIFEST")&&!c.manifestHash().equals(row.get("sha256")))throw new CatalogSyncException("SYNC_STORED_HASH_INVALID");return body;
    }
    private Map<String,Object> current(Claim c){
        var p=publication();var j=jdbc.queryForMap("SELECT j.*,g.parent_id FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE j.id=? FOR UPDATE",c.id());
        if(!c.owner().equals(j.get("lease_owner"))||c.revision()!=((Number)j.get("revision")).longValue()||c.publicationRevision()!=((Number)p.get("revision")).longValue()
                ||!List.of("BOOTSTRAP","AVAILABLE").contains(p.get("state"))||!Objects.equals(j.get("parent_id"),p.get("active_generation_id"))||!c.phase().equals(j.get("phase"))||!time(c.id(),"lease_until").isAfter(now()))return null;
        return j;
    }
    @Transactional
    public boolean progress(Claim c,String remoteState){
        if(current(c)==null)return false;String phase=c.phase();int chunk=c.chunk();String state="UPLOADING",error=null;LocalDateTime due=now();
        if("ACTIVE".equals(remoteState)){
            // An activation not performed by this worker is a disagreement, never an implicit success.
            jdbc.update("UPDATE publication_control SET state='ERROR',revision=revision+1 WHERE id=1");stop(c.id(),"SYNC_UNEXPECTED_ACTIVE",now());return true;
        }
        if("FAILED".equals(remoteState)){stop(c.id(),"SYNC_REMOTE_FAILED",now());return true;}
        switch(phase){
            case "MANIFEST"->phase=c.chunkCount()==0?"PREPARE":"CHUNKS";
            case "CHUNKS"->{chunk++;if(chunk==c.chunkCount())phase="PREPARE";}
            case "PREPARE"->{phase="STATUS";state="PREPARING";due=now().plusSeconds(30);}
            case "STATUS"->{state="PREPARING";due=now().plusSeconds(30);if("READY".equals(remoteState)){phase="WAIT_PROOF";error="SYNC_PROOF_SCHEMA_PENDING";}}
            default->throw new CatalogSyncException("SYNC_PHASE_INVALID");
        }
        jdbc.update("UPDATE catalog_sync_jobs SET state=?,phase=?,next_chunk=?,attempts=0,error_code=?,next_attempt_at=?,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",state,phase,chunk,error,due,now(),c.id());return true;
    }
    @Transactional
    public boolean fail(Claim c,CatalogSyncException failure){
        var j=current(c);if(j==null)return false;int attempts=((Number)j.get("attempts")).intValue()+1;
        String code=failure.code().matches("SYNC_[A-Z_]{1,58}")?failure.code():"SYNC_FAILED";
        if(!failure.retryable()||attempts>=5){stop(c.id(),code,now());jdbc.update("UPDATE catalog_sync_jobs SET attempts=? WHERE id=?",attempts,c.id());}
        else jdbc.update("UPDATE catalog_sync_jobs SET state='RETRY',attempts=?,error_code=?,next_attempt_at=?,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",attempts,code,now().plusSeconds(new long[]{5,15,60,300}[attempts-1]),now(),c.id());
        return true;
    }
    private void stop(long id,String code,LocalDateTime time){jdbc.update("UPDATE catalog_sync_jobs SET state='FAILED',error_code=?,lease_owner=NULL,lease_until=NULL,revision=revision+1,updated_at=? WHERE id=?",code,time,id);}
    private LocalDateTime time(long id,String column){return jdbc.queryForObject("SELECT "+column+" FROM catalog_sync_jobs WHERE id=?",(r,n)->r.getObject(1,LocalDateTime.class),id);}
}
