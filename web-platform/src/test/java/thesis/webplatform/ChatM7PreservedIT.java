package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.chat.*;
import thesis.webplatform.chat.ai.AiChatClient;
import static org.assertj.core.api.Assertions.*;

/** Retained-safe SQL tests: every row rolls back, no cleanup/seed/publication
 * rewrite or HTTP/provider. M1's real frozen publication is read, never replaced. */
@SpringBootTest @ActiveProfiles("db-test") @Transactional
class ChatM7PreservedIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    Clock clock;Instant at;long convBaseline,turnBaseline;List<Long> before;
    ConversationService conversations;ChatTurnService turns;ChatCompletionService completion;
    final ChatOwner guest=new ChatOwner(null,"a".repeat(64));
    @BeforeEach void fixture(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        before=counts();
        convBaseline=jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM conversations",Long.class);
        turnBaseline=jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM chat_turns",Long.class);
        var source=jdbc.queryForObject("SELECT f.source_updated_at FROM publication_control pc JOIN catalog_generations g ON g.id=pc.active_generation_id JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE pc.id=1 AND pc.state='AVAILABLE'",(r,n)->r.getObject(1,LocalDateTime.class));
        at=source.toInstant(ZoneOffset.UTC).plusSeconds(3600);clock=Clock.fixed(at,ZoneOffset.UTC);
        var policy=new ChatDemoPolicy(true,at.plusSeconds(10800).toString(),convBaseline,turnBaseline,clock);
        conversations=new ConversationService(jdbc,clock,policy);turns=new ChatTurnService(jdbc,clock,policy);
        completion=new ChatCompletionService(jdbc,clock,new CatalogReadService(jdbc,json,clock),json);
    }
    List<Long> counts(){return List.of("conversations","chat_turns","turn_recommendations","accounts","orders","payment_events","payment_query_jobs","stock_movements").stream().map(t->jdbc.queryForObject("SELECT COUNT(*) FROM "+t,Long.class)).toList();}
    @AfterTransaction void preserved(){assertThat(counts()).isEqualTo(before);}
    @Test void conversationLimitIncludesRestartButRestartReceiptReplaysAfterExpiry(){
        var first=conversations.create(guest);var child=conversations.restart(guest,first.conversation_id());
        conversations.create(guest);conversations.create(guest);
        assertThatThrownBy(()->conversations.create(guest)).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_DEMO_LIMIT"));
        var expiredClock=Clock.fixed(at.plusSeconds(10800),ZoneOffset.UTC);
        var expired=new ConversationService(jdbc,expiredClock,new ChatDemoPolicy(true,at.plusSeconds(10800).toString(),convBaseline,turnBaseline,expiredClock));
        assertThat(expired.restart(guest,first.conversation_id()).conversation_id()).isEqualTo(child.conversation_id());
        assertThatThrownBy(()->expired.create(guest)).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_DEMO_EXPIRED"));
    }
    @Test void twelveStoredTurnsThenLimitWithExactReplayBeforeLimitAndExpiry(){
        var conversation=conversations.create(guest);ChatInput first=null;
        for(int n=0;n<12;n++){
            var input=new ChatInput(UUID.randomUUID().toString(),"Synthetic M7 fixture "+n);if(first==null)first=input;
            var claim=turns.claim(guest,conversation.conversation_id(),input).claim();var started=turns.beginCall(claim);
            var result=new AiChatClient.Result(UUID.randomUUID().toString(),"Synthetic fixture response",AiChatClient.Action.ASK_HARD_SLOT,json.createObjectNode(),List.of(),claim.generationPublicId(),claim.fxPublicId(),false);
            assertThat(completion.complete(claim,result,started,started,0)).isTrue();
        }
        var expiredClock=Clock.fixed(at.plusSeconds(10800),ZoneOffset.UTC);
        var expired=new ChatTurnService(jdbc,expiredClock,new ChatDemoPolicy(true,at.plusSeconds(10800).toString(),convBaseline,turnBaseline,expiredClock));
        assertThat(expired.claim(guest,conversation.conversation_id(),first).claim()).isNull();
        assertThatThrownBy(()->turns.claim(guest,conversation.conversation_id(),new ChatInput(UUID.randomUUID().toString(),"No new call"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_DEMO_LIMIT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>?",Long.class,turnBaseline)).isEqualTo(12);
        assertThatThrownBy(()->expired.claim(new ChatOwner(null,"b".repeat(64)),conversation.conversation_id(),new ChatInput(UUID.randomUUID().toString(),"Foreign owner"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_NOT_FOUND"));
    }
}
