package thesis.webplatform.chat;

import java.time.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConversationService {
    public record Conversation(String conversation_id,String state,String previous_conversation_id,String replacement_conversation_id,
                               String generation_id,LocalDateTime created_at) {}
    private record Row(long id,String publicId,Long previous,Long replacement,Long generation,String state,Long processing,long bindingRevision,long rowVersion,LocalDateTime createdAt) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final ChatDemoPolicy demo;
    public ConversationService(JdbcTemplate jdbc,Clock clock){this(jdbc,clock,ChatDemoPolicy.disabled(clock));}
    @Autowired
    public ConversationService(JdbcTemplate jdbc,Clock clock,ChatDemoPolicy demo){this.jdbc=jdbc;this.clock=clock;this.demo=demo;}
    @Transactional
    public Conversation create(ChatOwner owner){demo.lockForConversation(jdbc);ChatAuthorization.require(jdbc,owner,true);demo.conversation(jdbc);return view(insert(owner,null));}
    @Transactional(readOnly=true)
    public Conversation read(ChatOwner owner,String id){ChatAuthorization.require(jdbc,owner,false);return view(owned(owner,id,false));}
    @Transactional
    public Conversation restart(ChatOwner owner,String id){
        demo.lockForConversation(jdbc);ChatAuthorization.require(jdbc,owner,true);var old=owned(owner,id,true);
        if(old.replacement()!=null)return view(ownedInternal(owner,old.replacement()));
        demo.conversation(jdbc);
        long revision=increment(old.rowVersion()),binding=increment(old.bindingRevision());var now=now();
        if(old.processing()!=null){
            int cancelled=jdbc.update("UPDATE chat_turns SET status='UNKNOWN',lease_until=NULL,error_code='AI_RESULT_UNKNOWN',completed_at=? WHERE id=? AND conversation_id=? AND status='PROCESSING'",now,old.processing(),old.id());
            if(cancelled!=1)throw new ChatRequestException(409,"CHAT_STATE_CONFLICT","Hội thoại đã thay đổi; vui lòng tải lại.");
        }
        var child=insert(owner,owner.account()==null?null:old.id());
        jdbc.update("UPDATE conversations SET state='REPLACED',replacement_conversation_id=?,processing_turn_id=NULL,binding_revision=?,row_version=?,updated_at=? WHERE id=?",child.id(),binding,revision,now,old.id());
        return view(child);
    }
    private Row insert(ChatOwner owner,Long previous){
        for(int attempt=0;attempt<3;attempt++){
            String id=UUID.randomUUID().toString();var now=now();
            try{
                jdbc.update("INSERT INTO conversations(public_id,account_id,guest_session_hash,previous_conversation_id,state,created_at,updated_at) VALUES(?,?,?,?,'ACTIVE',?,?)",id,owner.account()==null?null:owner.account().id(),owner.guestHash(),previous,now,now);
                return owned(owner,id,false);
            }catch(DuplicateKeyException e){
                if(!jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM conversations WHERE public_id=?)",Boolean.class,id))throw new ChatRequestException(409,"CHAT_STATE_CONFLICT","Hội thoại đã thay đổi; vui lòng tải lại.");
            }
        }throw new ChatRequestException(503,"CHAT_ID_UNAVAILABLE","Chưa thể tạo hội thoại; vui lòng thử lại sau.");
    }
    private Row owned(ChatOwner owner,String publicId,boolean lock){
        try{if(publicId==null||!UUID.fromString(publicId).toString().equals(publicId))throw ChatOwner.missing();}catch(IllegalArgumentException e){throw ChatOwner.missing();}
        return query(owner,"c.public_id=?",publicId,lock);
    }
    private Row ownedInternal(ChatOwner owner,long id){return query(owner,"c.id=?",id,false);}
    private Row query(ChatOwner owner,String predicate,Object id,boolean lock){
        String scope=owner.account()!=null?"c.account_id=?":"c.guest_session_hash=? AND c.account_id IS NULL";
        Object key=owner.account()!=null?owner.account().id():owner.guestHash();
        var rows=jdbc.query("SELECT c.id,c.public_id,c.previous_conversation_id,c.replacement_conversation_id,c.generation_id,c.state,c.processing_turn_id,c.binding_revision,c.row_version,c.created_at FROM conversations c WHERE "+predicate+" AND "+scope+(lock?" FOR UPDATE":""),
                (r,n)->new Row(r.getLong(1),r.getString(2),(Long)r.getObject(3),(Long)r.getObject(4),(Long)r.getObject(5),r.getString(6),(Long)r.getObject(7),r.getLong(8),r.getLong(9),r.getObject(10,LocalDateTime.class)),id,key);
        if(rows.size()!=1)throw ChatOwner.missing();return rows.get(0);
    }
    private Conversation view(Row row){
        return new Conversation(row.publicId(),row.state(),reference("conversations",row.previous()),reference("conversations",row.replacement()),reference("catalog_generations",row.generation()),row.createdAt());
    }
    private String reference(String table,Long id){return id==null?null:jdbc.queryForObject("SELECT public_id FROM "+table+" WHERE id=?",String.class,id);}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private static long increment(long value){try{return Math.addExact(value,1);}catch(ArithmeticException e){throw new ChatRequestException(409,"CHAT_VERSION_EXHAUSTED","Hội thoại cần được kiểm tra trước khi tiếp tục.");}}
}
