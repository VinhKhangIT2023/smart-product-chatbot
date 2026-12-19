package thesis.webplatform.chat;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.*;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.catalog.sync.CatalogProofReader;
import thesis.webplatform.catalog.sync.CatalogManualProjection;
import thesis.webplatform.chat.ai.*;

/** V2 local transactions only; the coordinator owns every HTTP boundary. */
@Service
public class ChatV2TurnService {
    public record Claim(ChatTurnService.Claim turn,ChatOwner owner,JsonNode binding,long webRevision,AiChatV2Client.Prepared prepared) {
        public Claim {binding=binding.deepCopy();}
        @Override public JsonNode binding(){return binding.deepCopy();}
        @Override public String toString(){return "ChatV2Claim[redacted]";}
    }
    public record Admission(ChatTurnService.TurnView turn,Claim claim) {}
    private final JdbcTemplate jdbc;private final ChatTurnService turns;private final ChatCompletionService completions;
    private final CatalogReadService catalog;private final CatalogProofReader proofs;private final ObjectMapper json;private final Clock clock;
    public ChatV2TurnService(JdbcTemplate jdbc,ChatTurnService turns,ChatCompletionService completions,CatalogReadService catalog,CatalogProofReader proofs,ObjectMapper json,Clock clock){
        this.jdbc=jdbc;this.turns=turns;this.completions=completions;this.catalog=catalog;this.proofs=proofs;this.json=json;this.clock=clock;
    }
    @Transactional
    public Admission claim(ChatOwner owner,String conversation,ChatInput input,AiChatV2Client.Prepared prepared){
        var admitted=turns.claim(owner,conversation,input);if(admitted.claim()==null)return new Admission(admitted.turn(),null);
        var turn=admitted.claim();var cap=prepared.capability();
        var publication=jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1");
        if(!"AVAILABLE".equals(publication.get("state"))||!Objects.equals(publication.get("active_generation_id"),turn.generationId())
                ||!turn.generationPublicId().equals(cap.path("catalog_version").asString())||!Objects.equals(turn.fxPublicId(),nullable(cap.path("fx_snapshot_id"))))throw changed();
        var frozen=jdbc.queryForMap("SELECT g.proof_json,g.manifest_hash,m.job_public_id FROM catalog_generations g JOIN catalog_manifests m ON m.generation_id=g.id WHERE g.id=?",turn.generationId());
        var proof=json.readTree((String)frozen.get("proof_json"));
        boolean bge=Set.of("BGE_V2_M3_CPU_FP32","BGE_V2_M3_CPU_FP32_SERIAL").contains(cap.path("bge").asString());
        boolean live=cap.path("provider_mode").asString().equals("GUARDED_SHARED_LEDGER");
        if(live&&!bge||!live&&!cap.path("provider_mode").asString().equals("SYNTHETIC_NO_PAID_GRANT")||
                !proof.path("proof_schema_version").asString().equals(bge?"catalog-proof-v3":"catalog-proof-v2"))throw changed();
        proofs.verify(turn.generationId(),turn.generationPublicId(),(String)frozen.get("job_public_id"),(String)frozen.get("manifest_hash"),proof);
        var identity=cap.path("artifact_identity");var retrieval=proof.path("retrieval");
        if(!identity.path("artifact_ref").equals(bge?proof.path("reranker").path("ref"):retrieval.path("ref"))||!identity.path("retrieval_config").equals(retrieval.path("config"))
                ||!identity.path("retrieval_code").equals(retrieval.path("code_sha256"))||!identity.path("model_files").equals(retrieval.path("model_files_sha256")))throw changed();
        if(bge){
            if(!identity.path("base_retrieval_proof_sha256").equals(proof.path("base_retrieval_proof_sha256"))||
                    !identity.path("proof_sha256").asString().equals(thesis.webplatform.catalog.sync.CatalogBgeProofVerifier.hash(proof)))throw changed();
            for(String field:List.of("model","revision","model_files_sha256","code_sha256","config"))
                if(!identity.path("reranker").path(field).equals(proof.path("reranker").path(field)))throw changed();
        }
        var old=jdbc.queryForMap("SELECT ai_session_id,ai_binding_json FROM conversations WHERE id=?",turn.conversationId());
        JsonNode prior=old.get("ai_binding_json")==null?null:json.readTree((String)old.get("ai_binding_json"));
        if(prior==null&&old.get("ai_session_id")!=null)throw changed(); // Never attach v2 to a legacy context.
        var binding=json.createObjectNode().put("owner_boundary",prior==null?UUID.randomUUID().toString():prior.path("owner_boundary").asString())
                .put("security_revision",owner.account()==null?0:owner.account().securityRevision()).put("engine_epoch",cap.path("engine_epoch").asString())
                .put("config_epoch",cap.path("config_epoch").asString()).put("catalog_version",turn.generationPublicId()).put("publication_revision",cap.path("ai_revision").longValue());
        // JSON persistence does not retain Java's IntNode/LongNode distinction.
        binding=json.readTree(json.writeValueAsBytes(binding)).asObject();
        if(prior!=null&&!prior.equals(binding))throw changed();
        Set<AiChatClient.PricingMode> modes=EnumSet.noneOf(AiChatClient.PricingMode.class);
        for(var mode:cap.path("allowed_pricing_modes"))if(turn.allowedModes().contains(AiChatClient.PricingMode.valueOf(mode.asString())))modes.add(AiChatClient.PricingMode.valueOf(mode.asString()));
        if(modes.isEmpty())throw changed();
        // The turn owns an immutable mode snapshot narrowed by both authorities.
        var narrowed=new ChatTurnService.Claim(turn.turnId(),turn.conversationId(),turn.conversationPublicId(),turn.clientTurnId(),turn.requestId(),turn.workerClaimId(),turn.bindingRevision(),
                turn.generationId(),turn.generationPublicId(),turn.fxId(),turn.fxPublicId(),turn.aiSessionId(),modes,turn.input(),turn.leaseUntil());
        long revision=((Number)publication.get("revision")).longValue();
        jdbc.update("UPDATE chat_turns SET protocol_version=2,web_publication_revision=?,ai_binding_json=?,allowed_pricing_modes=?,mode=?,config_reference=? WHERE id=?",
                revision,json.writeValueAsString(binding),json.writeValueAsString(modes.stream().map(Enum::name).sorted().toList()),live?"STAGING_LIVE_V2_BGE":bge?"SYNTHETIC_V2_BGE":"SYNTHETIC_CPU_V2",cap.path("config_epoch").asString(),turn.turnId());
        return new Admission(admitted.turn(),new Claim(narrowed,owner,binding,revision,prepared));
    }
    @Transactional
    public boolean bindSession(Claim claim,String sid){
        if(!AiChatV2Codec.uuid(sid))throw new IllegalArgumentException("Invalid bootstrap session.");
        if(!fence(claim))return false;
        jdbc.update("UPDATE conversations SET ai_session_id=?,ai_binding_json=? WHERE id=?",sid,json.writeValueAsString(claim.binding()),claim.turn().conversationId());
        jdbc.update("UPDATE chat_turns SET sent_ai_session_id=? WHERE id=?",sid,claim.turn().turnId());return true;
    }
    @Transactional
    public LocalDateTime beginCall(Claim claim,String sid){
        if(!fence(claim))return null;
        var saved=jdbc.queryForMap("SELECT ai_session_id,ai_binding_json FROM conversations WHERE id=?",claim.turn().conversationId());
        if(!Objects.equals(saved.get("ai_session_id"),sid)||saved.get("ai_binding_json")==null||!json.readTree((String)saved.get("ai_binding_json")).equals(claim.binding()))return null;
        return turns.beginCall(claim.turn());
    }
    @Transactional
    public boolean complete(Claim claim,AiChatV2Codec.Decoded decoded,LocalDateTime started,LocalDateTime finished,long duration){
        if(started==null||finished==null||duration<0)throw new IllegalArgumentException("Invalid observed v2 timing.");
        if(!fence(claim))return false;var body=decoded.body();var turn=claim.turn();String outcome=decoded.outcome();
        String session=jdbc.queryForObject("SELECT sent_ai_session_id FROM chat_turns WHERE id=?",String.class,turn.turnId());
        if(!Objects.equals(session,body.path("session_id").asString()))throw new AiChatException(AiChatException.Code.METADATA_MISMATCH);
        var safe=json.createObjectNode();safe.set("warnings",body.path("warnings"));safe.set("trace",body.path("trace"));
        if(json.writeValueAsBytes(safe).length>65536)throw new AiChatException(AiChatException.Code.RESPONSE_SIZE_INVALID);
        if(outcome.equals("SUCCESS")){
            var recommendations=new ArrayList<AiChatClient.Recommendation>();
            for(var card:body.path("recommended_products")){
                var snapshot=catalog.snapshotForTurn(turn.generationId(),turn.generationPublicId(),card.path("product_id").asString());
                // Existing completion still records invalid/disabled IDs as non-purchasable snapshots.
                if(snapshot.card()!=null){var web=snapshot.card();
                    var source=jdbc.queryForMap("SELECT r.revision_no,r.attributes,r.source_price_usd,r.actor_id,p.source FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=? AND p.product_id=?",turn.generationId(),web.product_id());
                    var attrs=CatalogManualProjection.project(json.readTree((String)source.get("attributes")),(String)source.get("source"),source.get("actor_id")!=null);
                    java.math.BigDecimal usd=(java.math.BigDecimal)source.get("source_price_usd");String returnedUsd=nullable(card.path("source_price_usd"));
                    if(((Number)source.get("revision_no")).longValue()!=card.path("content_revision").longValue()||!web.title().equals(card.path("title").asString())||!Objects.equals(web.effective_price_vnd(),card.path("effective_price_vnd").asString())
                            ||!web.pricing_mode().equals(card.path("pricing_mode").asString())||!Objects.equals(web.fx_snapshot_id(),nullable(card.path("fx_snapshot_id"))))throw new AiChatException(AiChatException.Code.METADATA_MISMATCH);
                    if(usd==null?returnedUsd!=null:returnedUsd==null||usd.compareTo(new java.math.BigDecimal(returnedUsd))!=0)throw new AiChatException(AiChatException.Code.METADATA_MISMATCH);
                    for(String field:List.of("brand","material","color"))if(!Objects.equals(nullable(attrs.path(field)),nullable(card.path(field))))throw new AiChatException(AiChatException.Code.METADATA_MISMATCH);
                    for(var quote:card.path("evidence")){String field=quote.path("field").asString();String fact=nullable(attrs.path(field));
                        if(fact==null||!fact.contains(quote.path("quote").asString()))throw new AiChatException(AiChatException.Code.METADATA_MISMATCH);}
                }
                recommendations.add(new AiChatClient.Recommendation(card.path("product_id").asString(),card.path("match_type").asString(),card.has("relaxed_constraint")?"Tiêu chí được nới: "+card.path("relaxed_constraint").asString():null,null));
            }
            var legacy=new AiChatClient.Result(body.path("session_id").asString(),body.path("reply").asString(),AiChatClient.Action.valueOf(body.path("action").asString()),body.path("slots"),recommendations,turn.generationPublicId(),turn.fxPublicId(),false);
            // The original claim's session may be null on the first turn. Bootstrap is already persisted.
            if(!completions.complete(turn,legacy,started,finished,duration))return false;
            int rank=0;for(var card:body.path("recommended_products"))jdbc.update("UPDATE turn_recommendations SET returned_payload_safe=? WHERE turn_id=? AND returned_rank=?",json.writeValueAsString(card),turn.turnId(),++rank);
            jdbc.update("UPDATE chat_turns SET trace_safe_json=?,hard_constraints_json=?,context_changed=FALSE WHERE id=?",json.writeValueAsString(safe),json.writeValueAsString(body.path("hard_constraints")),turn.turnId());
        }else{
            jdbc.update("UPDATE chat_turns SET status=?,reply_safe=?,action='RETRY',slots_json=?,hard_constraints_json=?,trace_safe_json=?,returned_generation_id=?,returned_ai_session_id=?,error_code=?,ai_finished_at=?,duration_ms=?,completed_at=?,lease_until=NULL WHERE id=?",
                    outcome,body.path("reply").asString(),json.writeValueAsString(body.path("slots")),json.writeValueAsString(body.path("hard_constraints")),json.writeValueAsString(safe),turn.generationId(),body.path("session_id").asString(),body.path("error_code").asString(),finished,duration,now(),turn.turnId());
            if(outcome.equals("FAILED")&&body.path("error_code").asString().equals("PROVIDER_RATE_LIMITED")){
                // AI confirmed refusal before generation and retained its
                // committed state. Keep the same binding/session; no replay.
                jdbc.update("UPDATE conversations SET processing_turn_id=NULL,row_version=row_version+1,updated_at=? WHERE id=?",now(),turn.conversationId());
            }else jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,binding_revision=binding_revision+1,row_version=row_version+1,updated_at=? WHERE id=?",now(),turn.conversationId());
        }
        // Trace/error persistence is part of this transaction too. A lock or
        // slow write after the snapshot fence must roll back the entire result.
        if(!now().isBefore(turn.leaseUntil()))throw new ChatRequestException(409,"CHAT_LEASE_EXPIRED","Lượt tư vấn chưa xác định kết quả; vui lòng bắt đầu cuộc mới.");
        return true;
    }
    /** A failure before POST/chat is known locally; bootstrap cannot call a provider. */
    @Transactional
    public boolean rejectBeforeDispatch(Claim claim){
        if(!fence(claim))return false;
        Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id=? AND ai_started_at IS NULL",Integer.class,claim.turn().turnId());if(count==null||count!=1)return false;
        jdbc.update("UPDATE chat_turns SET status='REJECTED',error_code='AI_PRE_DISPATCH_REJECTED',completed_at=?,lease_until=NULL WHERE id=?",now(),claim.turn().turnId());
        jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,binding_revision=binding_revision+1,row_version=row_version+1,updated_at=? WHERE id=?",now(),claim.turn().conversationId());return true;
    }
    private boolean fence(Claim claim){
        var t=claim.turn();var p=jdbc.queryForMap("SELECT state,revision,active_generation_id FROM publication_control WHERE id=1 FOR SHARE");
        // Authorization uses current DB security state, not only the dispatch principal.
        ChatAuthorization.require(jdbc,claim.owner(),true);
        var c=jdbc.queryForMap("SELECT state,binding_revision,generation_id,processing_turn_id FROM conversations WHERE id=? FOR UPDATE",t.conversationId());
        var turn=jdbc.queryForMap("SELECT status,worker_claim_id,lease_until FROM chat_turns WHERE id=? FOR UPDATE",t.turnId());
        return "AVAILABLE".equals(p.get("state"))&&((Number)p.get("revision")).longValue()==claim.webRevision()&&Objects.equals(p.get("active_generation_id"),t.generationId())
                &&"ACTIVE".equals(c.get("state"))&&((Number)c.get("binding_revision")).longValue()==t.bindingRevision()&&Objects.equals(c.get("generation_id"),t.generationId())&&Objects.equals(c.get("processing_turn_id"),t.turnId())
                &&"PROCESSING".equals(turn.get("status"))&&Objects.equals(turn.get("worker_claim_id"),t.workerClaimId())&&leaseActive(turn.get("lease_until"));
    }
    private boolean leaseActive(Object value){LocalDateTime lease=value instanceof LocalDateTime at?at:value instanceof java.sql.Timestamp stamp?stamp.toLocalDateTime():null;return lease!=null&&now().isBefore(lease);}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private static String nullable(JsonNode node){return node.isNull()?null:node.asString();}
    private static ChatRequestException changed(){return new ChatRequestException(409,"CHAT_CONTEXT_CHANGED","Cấu hình hoặc danh mục tư vấn đã đổi; bắt đầu cuộc mới. Tin nhắn chưa được gửi.");}
}
