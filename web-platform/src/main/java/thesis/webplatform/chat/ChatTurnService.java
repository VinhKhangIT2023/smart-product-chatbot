package thesis.webplatform.chat;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import thesis.webplatform.chat.ai.AiChatV2Client;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.chat.ai.AiChatClient.PricingMode;
import thesis.webplatform.pricing.VndPricing;

/** Durable admission and lease fencing. This component never calls HTTP or replays a turn. */
@Service
public class ChatTurnService {
    public record TurnView(String conversation_id,String client_turn_id,String turn_no,String request_id,String status,String error_code) {
        @Override public String toString(){return "ChatTurnView[redacted]";}
    }
    public record Claim(long turnId,long conversationId,String conversationPublicId,String clientTurnId,String requestId,String workerClaimId,
                        long bindingRevision,long generationId,String generationPublicId,Long fxId,String fxPublicId,
                        String aiSessionId,Set<PricingMode> allowedModes,ChatInput input,LocalDateTime leaseUntil) {
        public Claim {allowedModes=Set.copyOf(allowedModes);}
        @Override public String toString(){return "ChatTurnClaim[redacted]";}
    }
    public record Admission(TurnView turn,Claim claim) {
        @Override public String toString(){return "ChatTurnAdmission[redacted]";}
    }
    private record Conversation(long id,String state,long next,long binding,long version,Long generation,String session,Long processing,String aiBinding) {}
    private record Publication(String state,Long generation) {}
    private record Generation(long id,String publicId,Long fx,String fxPublicId,Set<PricingMode> modes) {}
    private record Turn(long id,String client,long number,String request,String input,String hash,String status,String error,String worker,LocalDateTime lease,long binding,long generation,LocalDateTime started) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ChatDemoPolicy demo;
    private final ChatUsagePolicy usage;
    public ChatTurnService(JdbcTemplate jdbc,Clock clock){this(jdbc,clock,ChatDemoPolicy.disabled(clock));}
    public ChatTurnService(JdbcTemplate jdbc,Clock clock,ChatDemoPolicy demo){this(jdbc,clock,demo,ChatUsagePolicy.disabled(clock));}
    private final int leaseSeconds;
    private final boolean protocolV2;
    private final boolean waitForSerialCatalogUpdates;
    public ChatTurnService(JdbcTemplate jdbc,Clock clock,ChatDemoPolicy demo,ChatUsagePolicy usage){this(jdbc,clock,demo,usage,"1","CPU_SYNTHETIC");}
    public ChatTurnService(JdbcTemplate jdbc,Clock clock,ChatDemoPolicy demo,ChatUsagePolicy usage,String protocol,String composition){
        this(jdbc,clock,demo,usage,protocol,composition,true);
    }
    @Autowired
    public ChatTurnService(JdbcTemplate jdbc,Clock clock,ChatDemoPolicy demo,ChatUsagePolicy usage,
            @Value("${thesis.ai.protocol-version:1}") String protocol,
            @Value("${thesis.ai.v2.composition:CPU_SYNTHETIC}") String composition,
            @Value("${thesis.catalog.sync-worker-enabled:true}") boolean catalogSyncEnabled){
        this.jdbc=jdbc;this.clock=clock;this.demo=demo;this.usage=usage;
        this.protocolV2="2".equals(protocol);
        this.waitForSerialCatalogUpdates=protocolV2&&"BGE_SERIAL_LIVE".equals(composition)&&catalogSyncEnabled;
        this.leaseSeconds="2".equals(protocol)?AiChatV2Client.Composition.valueOf(composition).leaseSeconds():120;
    }

    public void requireCatalogReadyForChat(){
        if(waitForSerialCatalogUpdates&&jdbc.queryForObject("SELECT COUNT(*) FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED') AND phase IN ('PREPARE','STATUS','WAIT_PROOF')",Long.class)>0)
            throw new ChatRequestException(503,"CHAT_PROVIDER_NOT_READY","Đang cập nhật danh mục và giá. Vui lòng chờ rồi gửi lại; tin nhắn chưa được gửi.");
    }

    @Transactional
    public Admission claim(ChatOwner owner,String conversationPublicId,ChatInput input) {
        if(input==null)throw new ChatRequestException(422,"INVALID_CHAT_INPUT","Tin nhắn chưa hợp lệ.");
        // Same lock used by publication: retain it until the PROCESSING row is committed, never through HTTP.
        var publication=jdbc.query("SELECT state,active_generation_id FROM publication_control WHERE id=1 FOR UPDATE",(r,n)->new Publication(r.getString(1),(Long)r.getObject(2)));
        ChatAuthorization.require(jdbc,owner,true);var conversation=owned(owner,conversationPublicId,true);
        String hash=hash(input.message());var previous=turn(conversation.id(),input.clientTurnId(),true);
        if(previous!=null){
            if(!hash.equals(previous.hash())||!input.message().equals(previous.input()))throw new ChatRequestException(409,"TURN_CONFLICT","Mã lượt đã được dùng cho một tin nhắn khác.");
            return new Admission(view(conversationPublicId,previous),null);
        }
        requireCompatibleConversation(protocolV2,conversation.aiBinding());
        requireCatalogReadyForChat();
        demo.turn(jdbc);
        if(publication.size()!=1||!"AVAILABLE".equals(publication.get(0).state())||publication.get(0).generation()==null)throw unavailable();
        if(!"ACTIVE".equals(conversation.state()))throw contextLost();
        if(conversation.processing()!=null)throw new ChatRequestException(409,"CHAT_BUSY","Một lượt đang được xử lý; vui lòng chờ kết quả.");
        var generation=generation(publication.get(0).generation());
        if(conversation.generation()!=null&&!conversation.generation().equals(generation.id()))throw new ChatRequestException(409,"CHAT_CONTEXT_CHANGED","Danh mục đã đổi; vui lòng bắt đầu cuộc tư vấn mới.");
        usage.admit(jdbc,owner);
        long next=increment(conversation.next()),version=increment(conversation.version());var now=now();var lease=now.plusSeconds(leaseSeconds);
        String claimId=UUID.randomUUID().toString(),requestId=UUID.randomUUID().toString();
        String modes=generation.modes().contains(PricingMode.USD_DERIVED)?"[\"USD_DERIVED\",\"FIXED_VND\"]":"[\"FIXED_VND\"]";
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,status,worker_claim_id,lease_until,binding_revision,requested_generation_id,fx_snapshot_id,allowed_pricing_modes,sent_ai_session_id,received_at) VALUES(?,?,?,?,?,?,'PROCESSING',?,?,?,?,?,?,?,?)",
                conversation.id(),input.clientTurnId(),conversation.next(),requestId,input.message(),hash,claimId,lease,conversation.binding(),generation.id(),generation.fx(),modes,conversation.session(),now);
        var turn=turn(conversation.id(),input.clientTurnId(),false);
        jdbc.update("UPDATE conversations SET generation_id=?,processing_turn_id=?,next_turn_no=?,row_version=?,updated_at=? WHERE id=?",generation.id(),turn.id(),next,version,now,conversation.id());
        // DATETIME(6) may round JVM nanoseconds. Use the persisted deadline for every worker/fence decision.
        var claim=new Claim(turn.id(),conversation.id(),conversationPublicId,input.clientTurnId(),requestId,claimId,conversation.binding(),generation.id(),generation.publicId(),generation.fx(),generation.fxPublicId(),conversation.session(),generation.modes(),input,turn.lease());
        return new Admission(view(conversationPublicId,turn),claim);
    }

    @Transactional(readOnly=true)
    public TurnView read(ChatOwner owner,String conversationPublicId,String clientTurnId) {
        ChatAuthorization.require(jdbc,owner,false);var conversation=owned(owner,conversationPublicId,false);canonical(clientTurnId);
        var turn=turn(conversation.id(),clientTurnId,false);if(turn==null)throw ChatOwner.missing();return view(conversationPublicId,turn);
    }

    /** A replay does not need an available provider or a free worker slot. Claim rechecks under locks. */
    @Transactional(readOnly=true)
    public TurnView findExisting(ChatOwner owner,String conversationPublicId,ChatInput input) {
        if(input==null)throw new ChatRequestException(422,"INVALID_CHAT_INPUT","Tin nhắn chưa hợp lệ.");
        ChatAuthorization.require(jdbc,owner,false);var conversation=owned(owner,conversationPublicId,false);
        var previous=turn(conversation.id(),input.clientTurnId(),false);if(previous==null)return null;
        if(!hash(input.message()).equals(previous.hash())||!input.message().equals(previous.input()))throw new ChatRequestException(409,"TURN_CONFLICT","Mã lượt đã được dùng cho một tin nhắn khác.");
        return view(conversationPublicId,previous);
    }

    /** Commit the one-time dispatch marker before HTTP. A crash after this point is never retried. */
    @Transactional
    public LocalDateTime beginCall(Claim claim) {
        if(claim==null)return null;var conversation=internal(claim.conversationId());if(conversation==null)return null;
        var turn=internalTurn(claim.turnId());if(!ownsClaim(conversation,turn,claim))return null;
        var now=now();
        if(turn.lease()==null||!now.isBefore(turn.lease())){unknown(conversation,turn,now);return null;}
        if(turn.started()!=null)return null;
        jdbc.update("UPDATE chat_turns SET ai_started_at=? WHERE id=?",now,turn.id());
        // Return the same microsecond value that subsequent readback/completion will observe.
        return internalTurn(turn.id()).started();
    }

    /** Observed HTTP duration only; a recovered crash has no invented duration or finish time. */
    @Transactional
    public boolean markUnknownObserved(Claim claim,LocalDateTime finished,long durationMillis) {
        if(finished==null||durationMillis<0)throw new IllegalArgumentException("Invalid observed chat timing.");
        if(claim==null)return false;var conversation=internal(claim.conversationId());if(conversation==null)return false;
        var turn=internalTurn(claim.turnId());if(!ownsClaim(conversation,turn,claim)||turn.started()==null)return false;
        jdbc.update("UPDATE chat_turns SET ai_finished_at=?,duration_ms=? WHERE id=?",finished,durationMillis,turn.id());
        unknown(conversation,turn,now());return true;
    }

    @Transactional
    public boolean markUnknown(Claim claim) {
        if(claim==null)return false;var conversation=internal(claim.conversationId());if(conversation==null)return false;
        var turn=internalTurn(claim.turnId());
        if(!ownsClaim(conversation,turn,claim))return false;
        unknown(conversation,turn,now());return true;
    }

    /** Recover one candidate per short transaction. A scheduler must not hold an HTTP transaction. */
    @Transactional
    public boolean recoverExpired(long conversationId) {
        var conversation=internal(conversationId);if(conversation==null||conversation.processing()==null)return false;
        var turn=internalTurn(conversation.processing());var now=now();
        if(turn==null||!"PROCESSING".equals(turn.status())||turn.lease()==null||turn.lease().isAfter(now))return false;
        unknown(conversation,turn,now);return true;
    }
    @Transactional(readOnly=true)
    public List<Long> expiredCandidates(int limit) {
        if(limit<1||limit>100)throw new IllegalArgumentException("Recovery batch must be 1–100.");
        return jdbc.queryForList("SELECT conversation_id FROM chat_turns WHERE status='PROCESSING' AND lease_until<=? ORDER BY lease_until,id LIMIT ?",Long.class,now(),limit);
    }
    private void unknown(Conversation conversation,Turn turn,LocalDateTime now) {
        long binding=increment(conversation.binding()),version=increment(conversation.version());
        jdbc.update("UPDATE chat_turns SET status='UNKNOWN',lease_until=NULL,error_code='AI_RESULT_UNKNOWN',completed_at=? WHERE id=? AND status='PROCESSING'",now,turn.id());
        jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,binding_revision=?,row_version=?,updated_at=? WHERE id=?",binding,version,now,conversation.id());
    }
    private boolean ownsClaim(Conversation conversation,Turn turn,Claim claim) {
        return turn!=null&&"ACTIVE".equals(conversation.state())&&Objects.equals(conversation.processing(),claim.turnId())
                &&conversation.binding()==claim.bindingRevision()&&Objects.equals(conversation.generation(),claim.generationId())
                &&"PROCESSING".equals(turn.status())&&claim.workerClaimId().equals(turn.worker())
                &&turn.binding()==claim.bindingRevision()&&turn.generation()==claim.generationId();
    }
    private Conversation owned(ChatOwner owner,String publicId,boolean locking) {
        canonical(publicId);String scope=owner.account()!=null?"account_id=?":"guest_session_hash=? AND account_id IS NULL";
        Object key=owner.account()!=null?owner.account().id():owner.guestHash();
        var rows=jdbc.query(conversationSelect()+" WHERE public_id=? AND "+scope+(locking?" FOR UPDATE":""),this::conversation,publicId,key);
        if(rows.size()!=1)throw ChatOwner.missing();return rows.get(0);
    }
    private Conversation internal(long id) {
        var rows=jdbc.query(conversationSelect()+" WHERE id=? FOR UPDATE",this::conversation,id);return rows.isEmpty()?null:rows.get(0);
    }
    static void requireCompatibleConversation(boolean protocolV2,String aiBinding){
        if(!protocolV2&&aiBinding!=null)throw new ChatRequestException(409,"CHAT_CONTEXT_CHANGED","Hệ thống tư vấn đã đổi; vui lòng bắt đầu cuộc tư vấn mới. Lịch sử cũ vẫn được giữ.");
    }
    private static String conversationSelect(){return "SELECT id,state,next_turn_no,binding_revision,row_version,generation_id,ai_session_id,processing_turn_id,ai_binding_json FROM conversations";}
    private Conversation conversation(java.sql.ResultSet r,int n)throws java.sql.SQLException {
        return new Conversation(r.getLong(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(5),(Long)r.getObject(6),r.getString(7),(Long)r.getObject(8),r.getString(9));
    }
    private Turn turn(long conversation,String client,boolean locking) {
        var rows=jdbc.query(turnSelect()+" WHERE conversation_id=? AND client_turn_id=?"+(locking?" FOR UPDATE":""),this::turn,conversation,client);return rows.isEmpty()?null:rows.get(0);
    }
    private Turn internalTurn(long id) {
        var rows=jdbc.query(turnSelect()+" WHERE id=? FOR UPDATE",this::turn,id);return rows.isEmpty()?null:rows.get(0);
    }
    private static String turnSelect(){return "SELECT id,client_turn_id,turn_no,request_id,input_message,input_hash,status,error_code,worker_claim_id,lease_until,binding_revision,requested_generation_id,ai_started_at FROM chat_turns";}
    private Turn turn(java.sql.ResultSet r,int n)throws java.sql.SQLException {
        return new Turn(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getObject(10,LocalDateTime.class),r.getLong(11),r.getLong(12),r.getObject(13,LocalDateTime.class));
    }
    private Generation generation(long id) {
        var rows=jdbc.query("SELECT g.public_id,g.state,g.manifest_hash,g.proof_json,g.fx_snapshot_id,f.public_id,f.state,f.source_updated_at FROM catalog_generations g LEFT JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE g.id=?",(r,n)->{
            if(!"ACTIVE".equals(r.getString(2))||r.getString(3)==null||r.getString(4)==null)throw unavailable();
            Set<PricingMode> modes=EnumSet.of(PricingMode.FIXED_VND);var updated=r.getObject(8,LocalDateTime.class);
            if("VALIDATED".equals(r.getString(7))&&updated!=null&&VndPricing.age(updated.toInstant(ZoneOffset.UTC),clock.instant())!=VndPricing.FxAge.UNAVAILABLE)modes.add(PricingMode.USD_DERIVED);
            // Expected FX describes the immutable generation, even when age excludes USD_DERIVED from this request.
            return new Generation(id,r.getString(1),(Long)r.getObject(5),r.getString(6),Set.copyOf(modes));
        },id);
        if(rows.size()!=1)throw unavailable();return rows.get(0);
    }
    private static TurnView view(String conversation,Turn turn){return new TurnView(conversation,turn.client(),Long.toString(turn.number()),turn.request(),turn.status(),turn.error());}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private static String hash(String message){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(message.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException("Required SHA-256 is unavailable.");}}
    private static void canonical(String id){try{if(id==null||!UUID.fromString(id).toString().equals(id))throw ChatOwner.missing();}catch(IllegalArgumentException e){throw ChatOwner.missing();}}
    private static long increment(long value){try{return Math.addExact(value,1);}catch(ArithmeticException e){throw new ChatRequestException(409,"CHAT_VERSION_EXHAUSTED","Hội thoại cần được kiểm tra trước khi tiếp tục.");}}
    private static ChatRequestException unavailable(){return new ChatRequestException(503,"CATALOG_UNAVAILABLE","Danh mục chưa sẵn sàng để tư vấn; vui lòng thử lại sau.");}
    private static ChatRequestException contextLost(){return new ChatRequestException(409,"CHAT_CONTEXT_LOST","Cuộc tư vấn cần bắt đầu lại; lịch sử đã lưu được giữ nguyên.");}
}
