package thesis.webplatform.chat;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.catalog.sync.CatalogProofReader;
import thesis.webplatform.chat.ai.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatV2RefusalRecoveryTest {
    @Test void onlyConfirmedRefusalPreservesSessionAndBinding() {
        for(String error:List.of("PROVIDER_RATE_LIMITED","PROVIDER_DISPATCH_UNRESOLVED_HTTP_429")){
            var jdbc=mock(JdbcTemplate.class);var now=LocalDateTime.of(2026,11,21,0,0);
            var clock=Clock.fixed(now.toInstant(ZoneOffset.UTC),ZoneOffset.UTC);var json=JsonMapper.builder().build();
            String sid=UUID.randomUUID().toString(),worker=UUID.randomUUID().toString();
            var input=new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC");
            var turn=new ChatTurnService.Claim(1,2,UUID.randomUUID().toString(),input.clientTurnId(),UUID.randomUUID().toString(),worker,
                3,4,UUID.randomUUID().toString(),null,null,sid,Set.of(AiChatClient.PricingMode.FIXED_VND),input,now.plusMinutes(8));
            var claim=new ChatV2TurnService.Claim(turn,new ChatOwner(null,"a".repeat(64)),json.createObjectNode(),5,null);
            when(jdbc.queryForMap(contains("FROM publication_control"))).thenReturn(Map.of("state","AVAILABLE","revision",5L,"active_generation_id",4L));
            when(jdbc.queryForMap(contains("FROM conversations"),eq(2L))).thenReturn(Map.of("state","ACTIVE","binding_revision",3L,"generation_id",4L,"processing_turn_id",1L));
            when(jdbc.queryForMap(contains("FROM chat_turns"),eq(1L))).thenReturn(Map.of("status","PROCESSING","worker_claim_id",worker,"lease_until",now.plusMinutes(8)));
            when(jdbc.queryForObject(contains("sent_ai_session_id"),eq(String.class),eq(1L))).thenReturn(sid);
            var body=json.createObjectNode().put("outcome","FAILED").put("session_id",sid).put("reply","SYNTHETIC").put("error_code",error);
            body.set("slots",json.createObjectNode());body.set("hard_constraints",json.createArrayNode());body.set("warnings",json.createArrayNode());body.set("trace",json.createObjectNode());
            var service=new ChatV2TurnService(jdbc,mock(ChatTurnService.class),mock(ChatCompletionService.class),mock(CatalogReadService.class),mock(CatalogProofReader.class),json,clock);
            assertThat(service.complete(claim,new AiChatV2Codec.Decoded(body),now,now,0)).isTrue();
            if(error.equals("PROVIDER_RATE_LIMITED")){
                verify(jdbc).update(eq("UPDATE conversations SET processing_turn_id=NULL,row_version=row_version+1,updated_at=? WHERE id=?"),eq(now),eq(2L));
                verify(jdbc,never()).update(contains("SET state='CONTEXT_LOST'"),any(),any());
            }else verify(jdbc).update(contains("SET state='CONTEXT_LOST'"),eq(now),eq(2L));
        }
    }
}
