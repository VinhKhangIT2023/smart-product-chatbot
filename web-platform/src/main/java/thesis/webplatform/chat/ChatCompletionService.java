package thesis.webplatform.chat;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.chat.ai.AiChatClient;

/** Commit a decoded result once. Publication/product locks exist only during this local transaction. */
@Service
public class ChatCompletionService {
    private record Fence(long conversation,long binding,long version,Long generation,Long processing,String state) {}
    private record Turn(String state,String worker,long binding,long generation,LocalDateTime lease) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final CatalogReadService catalog;
    private final ObjectMapper json;
    public ChatCompletionService(JdbcTemplate jdbc,Clock clock,CatalogReadService catalog,ObjectMapper json){this.jdbc=jdbc;this.clock=clock;this.catalog=catalog;this.json=json;}

    @Transactional
    public boolean complete(ChatTurnService.Claim claim,AiChatClient.Result result,LocalDateTime started,LocalDateTime finished,long durationMillis) {
        if(claim==null||result==null||started==null||finished==null||durationMillis<0||result.recommendations().size()>AiChatClient.MAX_RECOMMENDATIONS
                ||!Objects.equals(result.catalogVersion(),claim.generationPublicId())||!Objects.equals(result.fxSnapshotId(),claim.fxPublicId()))throw new IllegalArgumentException("Invalid decoded chat completion metadata.");
        // Match admin's publication -> domain-row order; allow old claims to drain while SWITCHING.
        jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR SHARE",Long.class);
        var conversations=jdbc.query("SELECT id,binding_revision,row_version,generation_id,processing_turn_id,state FROM conversations WHERE id=? FOR UPDATE",
                (r,n)->new Fence(r.getLong(1),r.getLong(2),r.getLong(3),(Long)r.getObject(4),(Long)r.getObject(5),r.getString(6)),claim.conversationId());
        if(conversations.isEmpty())return false;var conversation=conversations.get(0);
        var turns=jdbc.query("SELECT status,worker_claim_id,binding_revision,requested_generation_id,lease_until FROM chat_turns WHERE id=? AND conversation_id=? FOR UPDATE",
                (r,n)->new Turn(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getObject(5,LocalDateTime.class)),claim.turnId(),claim.conversationId());
        if(turns.isEmpty())return false;var turn=turns.get(0);var now=now();
        if(!"ACTIVE".equals(conversation.state())||!Objects.equals(conversation.processing(),claim.turnId())||conversation.binding()!=claim.bindingRevision()
                ||!Objects.equals(conversation.generation(),claim.generationId())||!"PROCESSING".equals(turn.state())||!claim.workerClaimId().equals(turn.worker())
                ||turn.binding()!=claim.bindingRevision()||turn.generation()!=claim.generationId()||turn.lease()==null||!now.isBefore(turn.lease()))return false;
        long nextVersion=increment(conversation.version()),nextBinding=increment(conversation.binding());
        int rank=0;
        for(var recommendation:result.recommendations()) {
            rank++;var snapshot=catalog.snapshotForTurn(claim.generationId(),claim.generationPublicId(),recommendation.productId());
            String validation=snapshot.validationState();var card=snapshot.card();
            if(card!=null&&!claim.allowedModes().contains(AiChatClient.PricingMode.valueOf(card.pricing_mode()))){validation="PRICE_UNAVAILABLE";card=null;}
            var payload=json.createObjectNode().put("product_id",recommendation.productId()).put("match_type",recommendation.matchType()).put("near_reason",recommendation.nearReason()).put("_similarity_score",recommendation.similarityScore());
            jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,product_id,returned_payload_safe,card_snapshot_json,match_type,near_reason,similarity_score,validation_state) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    claim.turnId(),rank,recommendation.productId(),snapshot.productId(),json.writeValueAsString(payload),card==null?null:json.writeValueAsString(card),recommendation.matchType(),recommendation.nearReason(),recommendation.similarityScore()==null?null:recommendation.similarityScore().doubleValue(),validation);
        }
        // A product lock can outlast the remaining lease. Throw to roll back every snapshot already inserted.
        var completed=now();
        if(!completed.isBefore(turn.lease()))throw new ChatRequestException(409,"CHAT_LEASE_EXPIRED","Lượt tư vấn chưa xác định kết quả; vui lòng bắt đầu cuộc tư vấn mới.");
        boolean contextChanged=claim.aiSessionId()!=null&&!claim.aiSessionId().equals(result.sessionId());
        jdbc.update("UPDATE chat_turns SET status='COMPLETED',reply_safe=?,returned_generation_id=?,returned_ai_session_id=?,action=?,slots_json=?,context_changed=?,source_error_marker=?,error_code=?,ai_started_at=?,ai_finished_at=?,duration_ms=?,completed_at=?,lease_until=NULL WHERE id=?",
                result.reply(),claim.generationId(),result.sessionId(),result.action().name(),json.writeValueAsString(result.slots()),contextChanged,result.sourceErrorMarker(),result.sourceErrorMarker()?"AI_REPORTED_ERROR":null,started,finished,durationMillis,completed,claim.turnId());
        jdbc.update("UPDATE conversations SET ai_session_id=?,processing_turn_id=NULL,binding_revision=?,row_version=?,updated_at=? WHERE id=?",result.sessionId(),nextBinding,nextVersion,completed,claim.conversationId());
        return true;
    }
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private static long increment(long value){try{return Math.addExact(value,1);}catch(ArithmeticException e){throw new ChatRequestException(409,"CHAT_VERSION_EXHAUSTED","Hội thoại cần được kiểm tra trước khi tiếp tục.");}}
}
