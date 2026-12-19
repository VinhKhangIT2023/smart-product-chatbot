package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.admin.CatalogGenerationWriter;
import thesis.webplatform.config.MySqlTargetGuard;
import thesis.webplatform.pricing.*;

/** Explicit-target operator; recovery needs a separate exact upload checkpoint. */
@Component
@Profile({"aiu07-rehearsal","aiu07-demo"})
@ConditionalOnProperty(name="thesis.aiu07.operator-enabled",havingValue="true")
public class Aiu07RehearsalOperator implements ApplicationRunner {
    private final DataSource source;
    private final JdbcTemplate jdbc;
    private final Environment env;
    private final CatalogGenerationWriter writer;
    private final CatalogFreezeService freeze;
    private final CatalogSyncJobs sync;
    private final CatalogPublicationJobs publication;
    private final CatalogSyncHttpClient http;
    private final CatalogProofReader proofs;
    private final CatalogOperatorTransactions transactions;
    private final FxSnapshotService fx;
    private final FxHttpClient fxHttp;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ConfigurableApplicationContext context;
    @Value("${thesis.aiu07.action:status}") private String action;
    @Value("${thesis.aiu07.parent}") private String parent;
    @Value("${thesis.aiu07.successor:}") private String successor;
    @Value("${thesis.aiu07.report}") private String report;

    public Aiu07RehearsalOperator(DataSource source,JdbcTemplate jdbc,Environment env,CatalogGenerationWriter writer,
            CatalogFreezeService freeze,CatalogSyncJobs sync,CatalogPublicationJobs publication,CatalogSyncHttpClient http,
            CatalogProofReader proofs,CatalogOperatorTransactions transactions,PlatformTransactionManager tm,
            ObjectMapper json,ConfigurableApplicationContext context,FxSnapshotService fx,FxHttpClient fxHttp){
        this.source=source;this.jdbc=jdbc;this.env=env;this.writer=writer;this.freeze=freeze;this.sync=sync;
        this.publication=publication;this.http=http;this.proofs=proofs;this.transactions=transactions;
        this.tx=new TransactionTemplate(tm);this.json=json;this.context=context;
        this.fx=fx;this.fxHttp=fxHttp;
    }
    private void require(boolean ok,String code){if(!ok)throw new CatalogSyncException(code);}
    private void target()throws Exception{
        require(!env.matchesProfiles("db-test","aiu-staging"),"AIU07_PROFILE_CONFLICT");
        boolean demo=env.matchesProfiles("aiu07-demo");
        require(demo!=env.matchesProfiles("aiu07-rehearsal"),"AIU07_PROFILE_CONFLICT");
        String database=demo?"thesis_web":"thesis_web_aiu07_rehearsal";
        for(String flag:List.of("spring.flyway.enabled","thesis.mail.worker-enabled","thesis.payment.enabled",
                "thesis.payment.expiry-enabled","thesis.payment.reconciliation-enabled","thesis.chat.enabled",
                "thesis.fx.worker-enabled","thesis.fx.fetch-enabled","thesis.catalog.continuous-enabled",
                "thesis.catalog.freeze-enabled","thesis.catalog.sync-worker-enabled","thesis.catalog.operator-enabled"))
            require(!env.getProperty(flag,Boolean.class,true),"AIU07_UNSAFE_OPERATOR_FLAG");
        try(var connection=source.getConnection()){
            if(demo)MySqlTargetGuard.checkUrl(connection.getMetaData().getURL(),false);
            else MySqlTargetGuard.checkRehearsalUrl(connection.getMetaData().getURL());
            try(var s=connection.createStatement();var r=s.executeQuery("SELECT VERSION(),@@server_uuid,DATABASE(),CURRENT_USER(),@@session.time_zone")){
                require(r.next()&&"8.0.46".equals(r.getString(1))&&"c274c987-6628-11f1-986f-005056c00001".equals(r.getString(2))
                    &&database.equals(r.getString(3))&&(database+"_app@localhost").equals(r.getString(4))
                    &&Set.of("UTC","+00:00").contains(r.getString(5)),"AIU07_DATABASE_IDENTITY");
            }
            try(var s=connection.createStatement();var r=s.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")){
                require(r.next()&&!r.getString(2).isBlank(),"AIU07_TLS_REQUIRED");
            }
        }
        require("19".equals(jdbc.queryForObject("SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank DESC LIMIT 1",String.class)),"AIU07_SCHEMA_REQUIRED");
        CatalogFreezeService.uuid(parent);
    }
    private List<Map<String,Object>> pending(){
        return jdbc.queryForList("SELECT g.public_id version,p.public_id parent,j.state,j.phase,j.error_code FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id LEFT JOIN catalog_generations p ON p.id=g.parent_id WHERE j.state NOT IN ('DONE','SUPERSEDED') ORDER BY j.id");
    }
    private void oneSuccessor(){
        CatalogFreezeService.uuid(successor);var rows=pending();
        require(rows.size()<=1&&rows.stream().allMatch(r->successor.equals(r.get("version"))&&parent.equals(r.get("parent"))
            &&!Set.of("FAILED","RETRY").contains(r.get("state"))),"AIU07_QUEUE_CHANGED_OR_FAILED");
        require(!"ERROR".equals(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)),"AIU07_PUBLICATION_ERROR");
    }
    record UploadResumePin(String version,String parent,String job,String hash,long revision,int chunk,int attempts,String error) {}
    static void requireUploadResume(Map<String,Object> row,UploadResumePin pin){
        boolean valid=pin.revision()>=0&&pin.chunk()>=0&&pin.attempts()==1
            &&"SYNC_NETWORK_FAILURE".equals(pin.error())&&pin.hash()!=null&&pin.hash().matches("[a-f0-9]{64}");
        for(String value:List.of(pin.version(),pin.parent(),pin.job())){
            try{valid&=UUID.fromString(value).toString().equals(value);}catch(RuntimeException e){valid=false;}
        }
        valid&="RETRY".equals(row.get("state"))&&"CHUNKS".equals(row.get("phase"))
            &&"AVAILABLE".equals(row.get("publication_state"))&&pin.parent().equals(row.get("active_version"))
            &&pin.version().equals(row.get("version"))&&pin.parent().equals(row.get("parent"))
            &&pin.job().equals(row.get("job"))&&pin.hash().equals(row.get("manifest_hash"))
            &&pin.error().equals(row.get("error_code"))&&row.get("lease_until")==null
            &&row.get("revision") instanceof Number revision&&revision.longValue()==pin.revision()
            &&row.get("next_chunk") instanceof Number chunk&&chunk.intValue()==pin.chunk()
            &&row.get("attempts") instanceof Number attempts&&attempts.intValue()==pin.attempts()
            &&row.get("chunk_count") instanceof Number count&&pin.chunk()<count.intValue();
        if(!valid)throw new CatalogSyncException("AIU07_UPLOAD_RESUME_CHECKPOINT_CHANGED");
    }
    private Map<String,Object> resumeRow(){
        return jdbc.queryForMap("SELECT g.public_id version,parent.public_id parent,j.public_id job,m.sha256 manifest_hash,j.state,j.phase,j.revision,j.next_chunk,j.attempts,j.error_code,j.lease_until,m.chunk_count,p.state publication_state,active.public_id active_version FROM catalog_sync_jobs j JOIN catalog_generations g ON g.id=j.generation_id JOIN catalog_generations parent ON parent.id=g.parent_id JOIN catalog_manifests m ON m.generation_id=g.id JOIN publication_control p ON p.id=1 JOIN catalog_generations active ON active.id=p.active_generation_id WHERE g.public_id=?",successor);
    }
    static void requireUploadBatch(Map<String,Object> row,UploadResumePin pin){
        boolean valid=pin.revision()>=0&&pin.chunk()>=0&&pin.attempts()==0&&pin.error()==null
            &&pin.hash()!=null&&pin.hash().matches("[a-f0-9]{64}");
        for(String value:List.of(pin.version(),pin.parent(),pin.job())){
            try{valid&=UUID.fromString(value).toString().equals(value);}catch(RuntimeException e){valid=false;}
        }
        valid&="UPLOADING".equals(row.get("state"))&&"CHUNKS".equals(row.get("phase"))
            &&"AVAILABLE".equals(row.get("publication_state"))&&pin.parent().equals(row.get("active_version"))
            &&pin.version().equals(row.get("version"))&&pin.parent().equals(row.get("parent"))
            &&pin.job().equals(row.get("job"))&&pin.hash().equals(row.get("manifest_hash"))
            &&row.get("error_code")==null&&row.get("lease_until")==null
            &&row.get("revision") instanceof Number revision&&revision.longValue()==pin.revision()
            &&row.get("next_chunk") instanceof Number chunk&&chunk.intValue()==pin.chunk()
            &&row.get("attempts") instanceof Number attempts&&attempts.intValue()==0
            &&row.get("chunk_count") instanceof Number count&&count.intValue()==37&&pin.chunk()<37;
        if(!valid)throw new CatalogSyncException("AIU07_UPLOAD_BATCH_CHECKPOINT_CHANGED");
    }
    private Object uploadChunks(){
        oneSuccessor();
        var pin=new UploadResumePin(successor,parent,env.getRequiredProperty("thesis.aiu07.upload-job"),
            env.getRequiredProperty("thesis.aiu07.upload-hash"),env.getRequiredProperty("thesis.aiu07.upload-revision",Long.class),
            env.getRequiredProperty("thesis.aiu07.upload-chunk",Integer.class),0,null);
        int uploaded=0;
        while(pin.chunk()<37&&uploaded<37){
            final var expected=pin;
            var claim=tx.execute(status->{
                jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1 FOR UPDATE");
                requireUploadBatch(resumeRow(),expected);
                var c=sync.claimDue().orElseThrow(()->new CatalogSyncException("AIU07_UPLOAD_BATCH_NOT_DUE"));
                require(c.version().equals(expected.version())&&c.jobId().equals(expected.job())&&c.manifestHash().equals(expected.hash())
                    &&c.phase().equals("CHUNKS")&&c.chunk()==expected.chunk()&&c.revision()==expected.revision()+1,
                    "AIU07_UPLOAD_BATCH_CLAIM_CHANGED");
                return c;
            });
            // Each chunk keeps the normal transaction/HTTP/CAS path. The loop
            // never submits PREPARE or retries a failed request.
            try{http.execute(claim.version(),claim.phase(),claim.chunk(),sync.requestBody(claim));}
            catch(CatalogSyncException e){sync.fail(claim,e);throw e;}
            require(sync.progress(claim,null),"AIU07_UPLOAD_BATCH_PROGRESS_CAS_LOST");
            oneSuccessor();var after=resumeRow();
            require(after.get("next_chunk") instanceof Number next&&next.intValue()==pin.chunk()+1
                &&after.get("revision") instanceof Number revision&&revision.longValue()==claim.revision()+1,
                "AIU07_UPLOAD_BATCH_NOT_ADVANCED");
            uploaded++;pin=new UploadResumePin(pin.version(),pin.parent(),pin.job(),pin.hash(),claim.revision()+1,pin.chunk()+1,0,null);
        }
        var after=resumeRow();require(pin.chunk()==37&&"PREPARE".equals(after.get("phase")),"AIU07_UPLOAD_BATCH_NOT_COMPLETE");
        return Map.of("uploaded_chunks",uploaded,"next_chunk",37,"stopped_before_prepare",true,"pending",pending());
    }
    private Object execute(){
        return switch(action){
            case "upload-chunks" -> uploadChunks();
            case "resume-upload" -> {
                require(env.matchesProfiles("aiu07-demo")&&pending().size()==1,"AIU07_UPLOAD_RESUME_SCOPE");
                var pin=new UploadResumePin(successor,parent,env.getRequiredProperty("thesis.aiu07.resume-job"),
                    env.getRequiredProperty("thesis.aiu07.resume-hash"),env.getRequiredProperty("thesis.aiu07.resume-revision",Long.class),
                    env.getRequiredProperty("thesis.aiu07.resume-chunk",Integer.class),env.getRequiredProperty("thesis.aiu07.resume-attempts",Integer.class),
                    env.getRequiredProperty("thesis.aiu07.resume-error"));
                var claim=tx.execute(status->{
                    // Same publication-first lock order as claimDue/progress/fail.
                    jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1 FOR UPDATE");
                    requireUploadResume(resumeRow(),pin);
                    var c=sync.claimDue().orElseThrow(()->new CatalogSyncException("AIU07_UPLOAD_RESUME_NOT_DUE"));
                    require(c.version().equals(pin.version())&&c.jobId().equals(pin.job())&&c.manifestHash().equals(pin.hash())
                        &&c.phase().equals("CHUNKS")&&c.chunk()==pin.chunk()&&c.revision()==pin.revision()+1,
                        "AIU07_UPLOAD_RESUME_CLAIM_CHANGED");
                    return c;
                });
                // Normal CHUNKS path, outside the transaction. Never reset SQL state.
                try{http.execute(claim.version(),claim.phase(),claim.chunk(),sync.requestBody(claim));sync.progress(claim,null);}
                catch(CatalogSyncException e){sync.fail(claim,e);throw e;}
                oneSuccessor();
                var after=resumeRow();
                require(((Number)after.get("next_chunk")).intValue()==pin.chunk()+1,"AIU07_UPLOAD_RESUME_NOT_ADVANCED");
                yield Map.of("resumed_chunk",pin.chunk(),"next_chunk",after.get("next_chunk"),"pending",pending());
            }
            case "refresh-fx" -> {
                if(env.matchesProfiles("aiu07-rehearsal"))
                    require(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)==0,"AIU07_CHAT_NOT_DRAINED");
                require(pending().isEmpty(),"AIU07_QUEUE_NOT_EMPTY");
                require(parent.equals(jdbc.queryForObject("SELECT g.public_id FROM publication_control p JOIN catalog_generations g ON g.id=p.active_generation_id WHERE p.id=1",String.class)),"AIU07_PARENT_CHANGED");
                // Same claim/accept/stage/freeze path as the normal operator.
                // The generic fetch ApplicationRunner stays OFF to avoid a second actor.
                var result=new LinkedHashMap<String,Object>();var claim=fx.claimDue();
                if(claim.isPresent()){
                    try{var fetched=fxHttp.fetch();require(fx.accept(claim.get(),fetched),"AIU07_FX_STALE_CLAIM");
                        result.put("source_updated_at",fetched.sourceUpdatedAt().toString());
                        result.put("response_sha256",fetched.responseHash());
                    }catch(FxException e){fx.fail(claim.get(),e.code());throw new CatalogSyncException("SYNC_"+e.code());}
                }
                var staged=fx.stageLatest();result.put("stage",staged.orElse(null));
                staged.ifPresent(stage->freeze.freeze(stage.generationId()));
                yield result;
            }
            case "status" -> Map.of("pending",pending(),"publication",jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1"));
            case "stage-freeze" -> {
                var queued=tx.execute(status->{writer.lock();writer.requireStable();
                    require(pending().isEmpty(),"AIU07_QUEUE_NOT_EMPTY");
                    require(parent.equals(jdbc.queryForObject("SELECT g.public_id FROM publication_control p JOIN catalog_generations g ON g.id=p.active_generation_id WHERE p.id=1",String.class)),"AIU07_PARENT_CHANGED");
                    require(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class)==0,"AIU07_CHAT_NOT_DRAINED");
                    return writer.enqueue();});
                // Media preflight must run outside the staging transaction.
                yield Map.of("queued",queued,"frozen",freeze.freeze(queued.generationId()));
            }
            case "step" -> {oneSuccessor();new CatalogSyncWorker(sync,http,proofs).poll();
                oneSuccessor();new CatalogPublicationWorker(publication,http,proofs,json).poll();yield Map.of("pending",pending());}
            case "verify" -> {
                oneSuccessor();var local=transactions.observePublished();var g=local.generation();
                require(successor.equals(g.version()),"AIU07_SUCCESSOR_NOT_ACTIVE");
                var remote=http.execute(UUID.randomUUID().toString(),"ACTIVE",0,null);CatalogSyncHttpClient.validateActive(remote);
                require(g.version().equals(remote.path("active_version").asString())&&g.hash().equals(remote.path("manifest_sha256").asString())
                    &&json.readTree(g.proof()).equals(remote.path("proof")),"AIU07_PROOF_MISMATCH");
                proofs.verify(g.id(),g.version(),g.job(),g.hash(),remote.path("proof"));transactions.validatePublished(local);
                yield Map.of("version",g.version(),"manifest_sha256",g.hash(),"publication_revision",local.revision(),"full_frozen_proof","PASS");
            }
            default -> throw new CatalogSyncException("AIU07_ACTION_INVALID");
        };
    }
    @Override public void run(ApplicationArguments args)throws Exception{
        try{
            Path root=Path.of("tmp/aiu07/operator-receipts").toAbsolutePath().normalize();Files.createDirectories(root);
            Path path=Path.of(report).toAbsolutePath().normalize();
            require(path.getParent().toRealPath().equals(root.toRealPath()),"AIU07_REPORT_SCOPE");
            try(var output=Files.newOutputStream(path,StandardOpenOption.CREATE_NEW)){
                var result=new LinkedHashMap<String,Object>();result.put("action",action);
                try{target();result.put("data",execute());result.put("result","PASS");}
                catch(Exception e){result.put("result","REFUSED");result.put("error_code",e instanceof CatalogSyncException c?c.code():"AIU07_OPERATOR_FAILED");}
                output.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
            }
        }finally{context.close();}
    }
}
