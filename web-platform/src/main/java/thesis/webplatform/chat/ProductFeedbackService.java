package thesis.webplatform.chat;

import java.time.*;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** A choice belongs to an actual returned ID, not to today's sellable catalog. */
@Service
public class ProductFeedbackService {
    public record Feedback(String product_id,boolean suitable,LocalDateTime updated_at) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public ProductFeedbackService(JdbcTemplate jdbc,Clock clock){this.jdbc=jdbc;this.clock=clock;}
    @Transactional
    public Feedback save(ChatOwner owner,String conversation,String client,String product,boolean suitable) {
        ChatAuthorization.require(jdbc,owner,true);canonical(conversation);canonical(client);
        if(product==null||!product.matches("[A-Za-z0-9_-]{1,64}"))throw ChatOwner.missing();
        String scope=owner.account()!=null?"account_id=?":"guest_session_hash=? AND account_id IS NULL";
        Object key=owner.account()!=null?owner.account().id():owner.guestHash();
        var conversations=jdbc.queryForList("SELECT id FROM conversations WHERE public_id=? AND "+scope+" FOR UPDATE",Long.class,conversation,key);
        if(conversations.size()!=1)throw ChatOwner.missing();
        var turns=jdbc.queryForList("SELECT id FROM chat_turns WHERE conversation_id=? AND client_turn_id=? AND status='COMPLETED' FOR UPDATE",Long.class,conversations.get(0),client);
        if(turns.size()!=1)throw ChatOwner.missing();long turn=turns.get(0);
        if(!jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM turn_recommendations WHERE turn_id=? AND returned_product_id=?)",Boolean.class,turn,product))throw ChatOwner.missing();
        var rows=jdbc.query("SELECT suitable,updated_at FROM product_feedback WHERE turn_id=? AND returned_product_id=? FOR UPDATE",(r,n)->new Feedback(product,r.getBoolean(1),r.getObject(2,LocalDateTime.class)),turn,product);
        if(!rows.isEmpty()&&rows.get(0).suitable()==suitable)return rows.get(0);
        var now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        // The conversation lock serializes insert/update races; the unique key also guards persistence.
        if(rows.isEmpty())jdbc.update("INSERT INTO product_feedback(turn_id,returned_product_id,suitable,updated_at) VALUES(?,?,?,?)",turn,product,suitable,now);
        else jdbc.update("UPDATE product_feedback SET suitable=?,updated_at=? WHERE turn_id=? AND returned_product_id=?",suitable,now,turn,product);
        return jdbc.queryForObject("SELECT suitable,updated_at FROM product_feedback WHERE turn_id=? AND returned_product_id=?",(r,n)->new Feedback(product,r.getBoolean(1),r.getObject(2,LocalDateTime.class)),turn,product);
    }
    private static void canonical(String id){try{if(id==null||!UUID.fromString(id).toString().equals(id))throw ChatOwner.missing();}catch(IllegalArgumentException e){throw ChatOwner.missing();}}
}
