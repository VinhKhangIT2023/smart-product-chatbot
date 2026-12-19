package thesis.webplatform.chat;

import java.time.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Package B admission, serialized by the existing publication lock in claim(). */
@Component
public class ChatUsagePolicy {
    private static final ZoneId VIETNAM=ZoneId.of("Asia/Ho_Chi_Minh");
    private final boolean enabled;
    private final long baseline;
    private final Clock clock;
    public ChatUsagePolicy(@Value("${thesis.chat.standing.enabled:false}") boolean enabled,
                           @Value("${thesis.chat.standing.turn-baseline:0}") long baseline,Clock clock){
        if(baseline<0)throw new IllegalArgumentException("CHAT_USAGE_CONFIGURATION_INVALID");
        this.enabled=enabled;this.baseline=baseline;this.clock=clock;
    }
    public static ChatUsagePolicy disabled(Clock clock){return new ChatUsagePolicy(false,0,clock);}
    public void admit(JdbcTemplate jdbc,ChatOwner owner){
        if(!enabled)return;
        Instant at=clock.instant();
        var start=at.atZone(VIETNAM).toLocalDate().atStartOfDay(VIETNAM).toInstant();
        long count=jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>? AND received_at>=?",Long.class,baseline,utc(start));
        if(count>=100)throw new ChatRequestException(429,"CHAT_DAILY_LIMIT","Đã hết 100 lượt tư vấn hôm nay. Hạn mức ngày mới bắt đầu lúc 00:00 giờ Việt Nam; lịch sử vẫn xem được.");
        String scope=owner.account()!=null?"c.account_id=?":"c.account_id IS NULL AND c.guest_session_hash=?";
        Object key=owner.account()!=null?owner.account().id():owner.guestHash();
        long recent=jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns t JOIN conversations c ON c.id=t.conversation_id WHERE t.id>? AND t.received_at>? AND "+scope,Long.class,baseline,utc(at.minusSeconds(60)),key);
        int limit=owner.account()!=null?5:2;
        if(recent>=limit)throw new ChatRequestException(429,"CHAT_RATE_LIMIT","Bạn đang gửi nhanh hơn hạn mức "+limit+" lượt/phút. Vui lòng đợi rồi gửi lại chủ động; tin nhắn chưa được gửi.");
    }
    private static LocalDateTime utc(Instant at){return LocalDateTime.ofInstant(at,ZoneOffset.UTC);}
}
