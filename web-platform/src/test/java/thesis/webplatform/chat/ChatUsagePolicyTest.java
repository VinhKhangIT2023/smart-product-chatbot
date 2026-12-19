package thesis.webplatform.chat;

import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import thesis.webplatform.account.AccountPrincipal;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatUsagePolicyTest {
    @Test void dailyQuotaRejectsTheNextNewTurnBeforeCheckingOwnerRate() {
        var jdbc = mock(JdbcTemplate.class);
        var clock = Clock.fixed(Instant.parse("2026-11-06T16:59:59Z"), ZoneOffset.UTC);
        var policy = new ChatUsagePolicy(true, 0, clock);
        when(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>? AND received_at>=?",
                Long.class, 0L, LocalDateTime.parse("2026-11-05T17:00:00"))).thenReturn(100L);

        var owner = new ChatOwner(null, "a".repeat(64));
        assertEquals("CHAT_DAILY_LIMIT",
                assertThrows(ChatRequestException.class, () -> policy.admit(jdbc, owner)).code());
        verify(jdbc).queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>? AND received_at>=?",
                Long.class, 0L, LocalDateTime.parse("2026-11-05T17:00:00"));
        verifyNoMoreInteractions(jdbc);
    }

    @Test void vietnamMidnightIsPreviousUtcDayAtSeventeen(){
        var jdbc=mock(JdbcTemplate.class);var clock=Clock.fixed(Instant.parse("2026-10-17T17:00:00Z"),ZoneOffset.UTC);
        var policy=new ChatUsagePolicy(true,12,clock);var member=mock(AccountPrincipal.class);when(member.id()).thenReturn(2L);
        when(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>? AND received_at>=?",Long.class,12L,LocalDateTime.parse("2026-10-17T17:00:00"))).thenReturn(99L);
        String sql="SELECT COUNT(*) FROM chat_turns t JOIN conversations c ON c.id=t.conversation_id WHERE t.id>? AND t.received_at>? AND c.account_id=?";
        when(jdbc.queryForObject(sql,Long.class,12L,LocalDateTime.parse("2026-10-17T16:59:00"),2L)).thenReturn(4L,5L);
        policy.admit(jdbc,new ChatOwner(member,null));
        assertEquals("CHAT_RATE_LIMIT",assertThrows(ChatRequestException.class,()->policy.admit(jdbc,new ChatOwner(member,null))).code());
    }
    @Test void disabledPolicyDoesNotQuery(){
        var jdbc=mock(JdbcTemplate.class);ChatUsagePolicy.disabled(Clock.systemUTC()).admit(jdbc,new ChatOwner(null,"a".repeat(64)));verifyNoInteractions(jdbc);
    }
}
