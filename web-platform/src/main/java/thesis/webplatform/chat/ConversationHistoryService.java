package thesis.webplatform.chat;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ConversationHistoryService {
    public record Item(String conversation_id,String state,String turn_count,LocalDateTime created_at) {}
    public record Page(List<Item> items,int page,String total,boolean hasNext) {
        public Page {items=List.copyOf(items);}
    }
    private final JdbcTemplate jdbc;
    public ConversationHistoryService(JdbcTemplate jdbc){this.jdbc=jdbc;}
    @Transactional(readOnly=true)
    public Page list(ChatOwner owner,int page) {
        if(owner==null||owner.account()==null)throw new ChatRequestException(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập để xem lịch sử của bạn.");
        ChatAuthorization.require(jdbc,owner,false);
        if(page<0||page>1000000)throw ChatReadService.invalid();long account=owner.account().id(),offset=(long)page*20;
        long total=jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,account);
        var items=jdbc.query("SELECT c.public_id,c.state,(SELECT COUNT(*) FROM chat_turns t WHERE t.conversation_id=c.id),c.created_at FROM conversations c WHERE c.account_id=? ORDER BY c.created_at DESC,c.id DESC LIMIT 20 OFFSET ?",
                (r,n)->new Item(r.getString(1),r.getString(2),Long.toString(r.getLong(3)),r.getObject(4,LocalDateTime.class)),account,offset);
        return new Page(items,page,Long.toString(total),offset+items.size()<total);
    }
}
