package thesis.webplatform.chat;

import java.time.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Operator-approved finite session. Counters use retained SQL rows, never process RAM. */
@Component
public class ChatDemoPolicy {
    private final boolean enabled;
    private final Instant expires;
    private final long conversationBaseline,turnBaseline;
    private final Clock clock;
    public ChatDemoPolicy(@Value("${thesis.chat.demo.enabled:false}") boolean enabled,
                          @Value("${thesis.chat.demo.expires-at:}") String expires,
                          @Value("${thesis.chat.demo.conversation-baseline:0}") long conversationBaseline,
                          @Value("${thesis.chat.demo.turn-baseline:0}") long turnBaseline,Clock clock) {
        this.enabled=enabled;this.clock=clock;this.conversationBaseline=conversationBaseline;this.turnBaseline=turnBaseline;
        try {this.expires=enabled?Instant.parse(expires):null;}
        catch(RuntimeException failure){throw new IllegalArgumentException("CHAT_DEMO_CONFIGURATION_INVALID");}
        if(conversationBaseline<0||turnBaseline<0)throw new IllegalArgumentException("CHAT_DEMO_CONFIGURATION_INVALID");
    }
    public static ChatDemoPolicy disabled(Clock clock){return new ChatDemoPolicy(false,"",0,0,clock);}
    public void lockForConversation(JdbcTemplate jdbc){if(enabled)jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);}
    public void conversation(JdbcTemplate jdbc){check(jdbc,"conversations",conversationBaseline,4);}
    public void turn(JdbcTemplate jdbc){check(jdbc,"chat_turns",turnBaseline,12);}
    private void check(JdbcTemplate jdbc,String table,long baseline,int limit){
        if(!enabled)return;
        if(!clock.instant().isBefore(expires))throw new ChatRequestException(503,"CHAT_DEMO_EXPIRED","Phiên demo AI đã hết thời hạn. Nội dung đã lưu vẫn xem được; cần người vận hành chuẩn bị phiên được duyệt trước khi gửi mới.");
        if(jdbc.queryForObject("SELECT COUNT(*) FROM "+table+" WHERE id>?",Long.class,baseline)>=limit)
            throw new ChatRequestException(503,"CHAT_DEMO_LIMIT","Đã hết hạn mức cuộc tư vấn hoặc lượt gửi của phiên demo AI. Nội dung đã lưu vẫn xem được; không tự gửi lại.");
    }
}
