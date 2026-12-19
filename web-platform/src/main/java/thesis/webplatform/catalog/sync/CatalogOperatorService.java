package thesis.webplatform.catalog.sync;

import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import tools.jackson.databind.*;
import thesis.webplatform.pricing.*;

/** Explicit local commands; no browser endpoints, no automatic ERROR reopen. */
@Service
@ConditionalOnProperty(name="thesis.catalog.operator-enabled",havingValue="true")
public class CatalogOperatorService {
    private final JdbcTemplate jdbc;private final CatalogSyncHttpClient http;private final CatalogProofReader proofs;
    private final CatalogOperatorTransactions transactions;private final CatalogSyncJobs sync;
    private final CatalogPublicationJobs publication;private final CatalogRollbackService rollback;private final ObjectMapper json;
    private final CatalogFreezeService freezer;private final FxSnapshotService fx;private final FxHttpClient fxHttp;
    public CatalogOperatorService(JdbcTemplate jdbc,CatalogSyncHttpClient http,CatalogProofReader proofs,CatalogOperatorTransactions transactions,
                                  CatalogSyncJobs sync,CatalogPublicationJobs publication,CatalogRollbackService rollback,ObjectMapper json,CatalogFreezeService freezer,FxSnapshotService fx,FxHttpClient fxHttp){
        this.jdbc=jdbc;this.http=http;this.proofs=proofs;this.transactions=transactions;this.sync=sync;this.publication=publication;this.rollback=rollback;this.json=json;
        this.freezer=freezer;this.fx=fx;this.fxHttp=fxHttp;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Map<String,Object> status(){
        var p=jdbc.queryForMap("SELECT p.state,p.revision,g.public_id active_version,g.manifest_hash active_manifest_sha256,j.public_id switching_job FROM publication_control p LEFT JOIN catalog_generations g ON g.id=p.active_generation_id LEFT JOIN catalog_sync_jobs j ON j.id=p.switching_job_id WHERE p.id=1");
        var jobs=jdbc.queryForList("SELECT j.public_id job_id,g.public_id version,parent.public_id parent_version,j.state,j.phase,j.revision,j.attempts,j.next_chunk,j.next_attempt_at,j.lease_until,j.preparation_deadline_at,j.error_code,m.sha256 manifest_sha256,m.chunk_count FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id LEFT JOIN catalog_generations parent ON parent.id=g.parent_id LEFT JOIN catalog_manifests m ON m.generation_id=g.id ORDER BY j.id LIMIT 101");
        boolean truncated=jobs.size()>100;if(truncated)jobs=new ArrayList<>(jobs.subList(0,100));
        // A bounded history window must not hide an unresolved head behind >100 DONE rows.
        var heads=jdbc.queryForList("SELECT j.public_id job_id,j.error_code,m.sha256 manifest_sha256 FROM catalog_sync_jobs j LEFT JOIN catalog_manifests m ON m.generation_id=j.generation_id WHERE j.state NOT IN ('DONE','SUPERSEDED') ORDER BY j.id LIMIT 1");
        var head=heads.isEmpty()?null:heads.get(0);
        String blocker=head==null?null:head.get("manifest_sha256")==null?"FROZEN_ARTIFACT_REQUIRED":head.get("error_code")!=null?(String)head.get("error_code"):"FIFO_HEAD_PENDING";
        var out=new LinkedHashMap<String,Object>();out.put("database",jdbc.queryForObject("SELECT DATABASE()",String.class));out.put("publication",p);out.put("jobs",jobs);out.put("jobs_truncated",truncated);out.put("fifo_blocker",blocker);
        out.put("limits","Status only. Publication proof and current FX eligibility are separate checks. No chat, payment or scientific acceptance.");return out;
    }
    public Map<String,Object> remoteStatus(){
        var node=active();var out=new LinkedHashMap<String,Object>();
        for(String key:List.of("state","active_version","manifest_sha256","fx_snapshot_id","revision"))out.put(key,node.path(key).isNull()?null:json.treeToValue(node.path(key),Object.class));
        out.put("proof_present",node.path("proof").isObject());return out;
    }
    public Map<String,Object> verifyPublished(){
        var observed=transactions.observePublished();var generation=observed.generation();
        var remote=active();
        if(!generation.version().equals(remote.path("active_version").asString())||!generation.hash().equals(remote.path("manifest_sha256").asString()))throw new CatalogSyncException("SYNC_ACTIVE_POINTER_MISMATCH");
        verified(generation,remote.path("proof"));
        var expected=proofs.expected(generation.id(),generation.version(),generation.job(),generation.hash());
        if(expected.fx()==null?!remote.path("fx_snapshot_id").isNull():!expected.fx().equals(remote.path("fx_snapshot_id").asString()))throw new CatalogSyncException("SYNC_ACTIVE_FX_MISMATCH");
        transactions.validatePublished(observed);
        var out=new LinkedHashMap<String,Object>();out.put("version",generation.version());out.put("job",generation.job());out.put("manifest_sha256",generation.hash());out.put("fx_snapshot_id",expected.fx());out.put("product_count",expected.count());out.put("taxonomy_count",expected.categories().size());out.put("publication_revision",observed.revision());out.put("ai_revision",remote.path("revision").asLong());out.put("full_frozen_proof","PASS");
        out.put("limits","Full publication identity/content proof; current pricing eligibility is checked separately at use. No inference/payment acceptance.");return out;
    }
    private JsonNode active(){var node=http.execute(UUID.randomUUID().toString(),"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(node);return node;}
    private void verified(CatalogOperatorTransactions.Generation generation,JsonNode proof){
        if(generation==null||generation.proof()==null||!json.readTree(generation.proof()).equals(proof))throw new CatalogSyncException("SYNC_ACTIVE_PROOF_MISMATCH");
        proofs.verify(generation.id(),generation.version(),generation.job(),generation.hash(),proof);
    }
    private void requirePrevious(CatalogOperatorTransactions.Observation observed,JsonNode remote){
        var previous=observed.previous();
        if(previous==null){if(!remote.path("active_version").isNull())throw new CatalogSyncException("SYNC_ACTIVE_POINTER_MISMATCH");return;}
        if(!previous.version().equals(remote.path("active_version").asString())||!previous.hash().equals(remote.path("manifest_sha256").asString()))throw new CatalogSyncException("SYNC_ACTIVE_POINTER_MISMATCH");
        verified(previous,remote.path("proof"));
    }
    public void reconcileError(CatalogOperatorTransactions.Identity identity){
        var observed=transactions.observe(identity,true);var target=observed.target();
        // Verify local immutable target first, even when remote still serves the old generation.
        if(target.proof()==null)throw new CatalogSyncException("SYNC_PROOF_MISSING");
        proofs.verify(target.id(),target.version(),target.job(),target.hash(),json.readTree(target.proof()));
        var remote=active();
        if(target.version().equals(remote.path("active_version").asString())){
            if(!target.hash().equals(remote.path("manifest_sha256").asString()))throw new CatalogSyncException("SYNC_ACTIVE_PROOF_MISMATCH");
            verified(target,remote.path("proof"));
        }else requirePrevious(observed,remote);
        transactions.resumeError(observed);
    }
    public void retryFailed(CatalogOperatorTransactions.Identity identity){
        var observed=transactions.observe(identity,false);var target=observed.target();
        proofs.expected(target.id(),target.version(),target.job(),target.hash());
        requirePrevious(observed,active());
        // FAILED remote preparation is repaired/retried explicitly in the AI operator tool first.
        if(List.of("STATUS","WAIT_PROOF").contains(observed.phase())){
            var remote=http.execute(target.version(),"STATUS",0,null);CatalogSyncHttpClient.validateStatus(remote,target.version(),target.job(),target.hash());
            if("FAILED".equals(remote.path("state").asString()))throw new CatalogSyncException("SYNC_REMOTE_FAILED_OPERATOR_RETRY_REQUIRED");
        }
        transactions.retryPreparation(observed);
    }
    public void step(){new CatalogSyncWorker(sync,http,proofs).poll();new CatalogPublicationWorker(publication,http,proofs,json).poll();}
    public void rollback(String version){rollback.request(version);}
    public CatalogFreezeService.Receipt freezeHead(){
        var heads=jdbc.queryForList("SELECT g.public_id FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id WHERE j.state NOT IN ('DONE','SUPERSEDED') ORDER BY j.id LIMIT 1",String.class);
        if(heads.isEmpty())throw new CatalogSyncException("SYNC_OPERATOR_NO_PENDING_JOB");
        return freezer.freeze(heads.get(0));
    }
    public Map<String,Object> refreshFx(){
        // A new rate must follow history; never mutate/reparent older mappings to make prices current.
        if(jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED')",Long.class)!=0)throw new CatalogSyncException("SYNC_FX_REQUIRES_DRAINED_QUEUE");
        var result=new LinkedHashMap<String,Object>();var claim=fx.claimDue();
        if(claim.isPresent()){
            try{var fetched=fxHttp.fetch();if(!fx.accept(claim.get(),fetched))throw new CatalogSyncException("SYNC_FX_STALE_CLAIM");
                result.put("source_updated_at",fetched.sourceUpdatedAt().toString());result.put("fetched_at",fetched.fetchedAt().toString());result.put("rate",fetched.rate().toPlainString());result.put("response_sha256",fetched.responseHash());
            }catch(FxException e){fx.fail(claim.get(),e.code());throw new CatalogSyncException("SYNC_"+e.code());}
        }
        var staged=fx.stageLatest();result.put("stage",staged.orElse(null));
        staged.ifPresent(stage->freezer.freeze(stage.generationId()));
        return result;
    }
    public Map<String,Object> drain(int seconds)throws InterruptedException{
        if(seconds<1||seconds>3600)throw new CatalogSyncException("SYNC_DRAIN_BOUND_INVALID");
        var allowed=new HashSet<>(jdbc.queryForList("SELECT public_id FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED') ORDER BY id",String.class));
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);int cycles=0;
        var transitions=new ArrayList<Map<String,Object>>();String previous="";
        while(System.nanoTime()<deadline){
            var state=status();var jobs=(List<Map<String,Object>>)state.get("jobs");
            var head=jobs.stream().filter(j->!Set.of("DONE","SUPERSEDED").contains(j.get("state"))).findFirst();
            if(Boolean.TRUE.equals(state.get("jobs_truncated")))throw new CatalogSyncException("SYNC_DRAIN_STATUS_TRUNCATED");
            if(head.isEmpty())return Map.of("outcome","DRAINED","cycles",cycles,"transitions",transitions);
            var h=head.get();if(!allowed.contains(h.get("job_id")))throw new CatalogSyncException("SYNC_DRAIN_QUEUE_CHANGED");
            var control=(Map<String,Object>)state.get("publication");
            if("FAILED".equals(h.get("state"))||"ERROR".equals(control.get("state")))throw new CatalogSyncException("SYNC_DRAIN_OPERATOR_REQUIRED");
            String marker=h.get("job_id")+":"+h.get("phase")+":"+h.get("state");
            if(!marker.equals(previous)){var event=new LinkedHashMap<String,Object>();event.put("time_utc",java.time.Instant.now().toString());event.putAll(h);transitions.add(event);previous=marker;System.out.println("CATALOG_DRAIN "+marker);}
            if(h.get("manifest_sha256")==null)freezeHead();
            step();cycles++;
            Thread.sleep(1000);
        }
        return Map.of("outcome","BOUNDED_CHECKPOINT","cycles",cycles,"transitions",transitions);
    }
}
