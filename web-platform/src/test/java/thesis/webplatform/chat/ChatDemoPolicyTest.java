package thesis.webplatform.chat;

import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatDemoPolicyTest {
    private static final Instant START=Instant.parse("2026-10-17T07:00:00Z");
    @Test void expiresAtBoundaryWithoutQueryingOrMutating(){
        var jdbc=mock(JdbcTemplate.class);
        var policy=new ChatDemoPolicy(true,START.toString(),0,0,Clock.fixed(START,ZoneOffset.UTC));
        assertEquals("CHAT_DEMO_EXPIRED",assertThrows(ChatRequestException.class,()->policy.turn(jdbc)).code());
        verifyNoInteractions(jdbc);
    }
    @Test void retainedCountersBoundConversationsAndTurns(){
        var jdbc=mock(JdbcTemplate.class);
        var policy=new ChatDemoPolicy(true,START.plusSeconds(10800).toString(),10,20,Clock.fixed(START,ZoneOffset.UTC));
        when(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE id>?",Long.class,10L)).thenReturn(3L,4L);
        when(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>?",Long.class,20L)).thenReturn(11L,12L);
        policy.conversation(jdbc);policy.turn(jdbc);
        assertEquals("CHAT_DEMO_LIMIT",assertThrows(ChatRequestException.class,()->policy.conversation(jdbc)).code());
        assertEquals("CHAT_DEMO_LIMIT",assertThrows(ChatRequestException.class,()->policy.turn(jdbc)).code());
    }
    @Test void badExpiryFailsClosed(){
        assertThrows(IllegalArgumentException.class,()->new ChatDemoPolicy(true,"",0,0,Clock.systemUTC()));
    }
}
