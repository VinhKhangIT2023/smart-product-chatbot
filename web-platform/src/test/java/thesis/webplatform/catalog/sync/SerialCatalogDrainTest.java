package thesis.webplatform.catalog.sync;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.chat.ChatDemoPolicy;
import thesis.webplatform.chat.ChatRequestException;
import thesis.webplatform.chat.ChatTurnService;
import thesis.webplatform.chat.ChatUsagePolicy;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SerialCatalogDrainTest {
    @Test void newSerialChatWaitsBeforeProviderPreparation(){
        var jdbc=mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(),eq(Long.class))).thenReturn(1L);
        var clock=Clock.systemUTC();
        var turns=new ChatTurnService(jdbc,clock,ChatDemoPolicy.disabled(clock),
                ChatUsagePolicy.disabled(clock),"2","BGE_SERIAL_LIVE");
        assertEquals("CHAT_PROVIDER_NOT_READY",
                assertThrows(ChatRequestException.class,turns::requireCatalogReadyForChat).code());
        when(jdbc.queryForObject(anyString(),eq(Long.class))).thenReturn(0L);
        assertDoesNotThrow(turns::requireCatalogReadyForChat);
    }

    @Test void prepareWaitsForCommittedChatClaimsToDrain(){
        var jdbc=mock(JdbcTemplate.class);
        when(jdbc.queryForMap(anyString())).thenReturn(
                Map.of("state","AVAILABLE","revision",1L,"active_generation_id",7L));
        var job=new HashMap<String,Object>();
        job.put("id",8L);job.put("generation_id",9L);job.put("parent_id",7L);
        job.put("sha256","a".repeat(64));job.put("state","UPLOADING");
        job.put("phase","PREPARE");job.put("revision",1L);job.put("next_chunk",37);
        job.put("chunk_count",37);job.put("version","version");job.put("public_id","job");
        when(jdbc.queryForList(anyString())).thenReturn(List.of(job));
        when(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class))
                .thenReturn(1L,0L);
        var jobs=new CatalogSyncJobs(jdbc,Clock.systemUTC(),JsonMapper.builder().build(),"BGE_SERIAL_LIVE");
        assertTrue(jobs.claimDue().isEmpty());
        assertEquals("PREPARE",jobs.claimDue().orElseThrow().phase());
    }

    @Test void pausedCatalogSyncDoesNotBlockSerialChat(){
        var jdbc=mock(JdbcTemplate.class);
        var clock=Clock.systemUTC();
        var turns=new ChatTurnService(jdbc,clock,ChatDemoPolicy.disabled(clock),
                ChatUsagePolicy.disabled(clock),"2","BGE_SERIAL_LIVE",false);
        assertDoesNotThrow(turns::requireCatalogReadyForChat);
        verifyNoInteractions(jdbc);
    }
}
