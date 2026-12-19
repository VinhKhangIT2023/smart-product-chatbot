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
import thesis.webplatform.chat.*;
import thesis.webplatform.chat.ai.AiChatClient;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.pricing.*;
import static org.assertj.core.api.Assertions.*;

/** Read the retained M1 publication; fixture chat/FX changes always roll back. */
@SpringBootTest @ActiveProfiles("db-test") @Transactional
class ContinuousDemoPreservedIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FxSnapshotService fx;
    @Autowired thesis.webplatform.catalog.admin.CatalogGenerationWriter generations;
    MutableClock clock;
    ConversationService conversations;
    ChatTurnService turns;
    ChatCompletionService completion;
    List<Long> before;
    Instant source;
    long baseline;
    final ChatOwner guest=new ChatOwner(null,"c".repeat(64));
    static class MutableClock extends Clock {
        Instant at;
        MutableClock(Instant at){this.at=at;}
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return at;}
    }
    List<Long> counts(){return List.of("conversations","chat_turns","turn_recommendations","accounts","orders","payment_events","payment_query_jobs","stock_movements","catalog_generations","catalog_sync_jobs","fx_snapshots").stream().map(t->jdbc.queryForObject("SELECT COUNT(*) FROM "+t,Long.class)).toList();}
    @BeforeEach void setup(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        before=counts();baseline=jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM chat_turns",Long.class);
        source=jdbc.queryForObject("SELECT f.source_updated_at FROM publication_control pc JOIN catalog_generations g ON g.id=pc.active_generation_id JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE pc.id=1 AND pc.state='AVAILABLE'",(r,n)->r.getObject(1,LocalDateTime.class)).toInstant(ZoneOffset.UTC);
        clock=new MutableClock(source.plusSeconds(3600));
        conversations=new ConversationService(jdbc,clock);
        turns=new ChatTurnService(jdbc,clock,ChatDemoPolicy.disabled(clock),new ChatUsagePolicy(true,baseline,clock));
        completion=new ChatCompletionService(jdbc,clock,new CatalogReadService(jdbc,json,clock),json);
    }
    @AfterTransaction void preserved(){assertThat(counts()).isEqualTo(before);}
    ChatInput input(){return new ChatInput(UUID.randomUUID().toString(),"Synthetic continuous policy fixture");}
    void complete(String conversation,ChatInput input){
        var claim=turns.claim(guest,conversation,input).claim();var started=turns.beginCall(claim);
        var result=new AiChatClient.Result(UUID.randomUUID().toString(),"Synthetic fixture reply",AiChatClient.Action.ASK_HARD_SLOT,json.createObjectNode(),List.of(),claim.generationPublicId(),claim.fxPublicId(),false);
        assertThat(completion.complete(claim,result,started,started,0)).isTrue();
    }
    @Test void rateAcrossConversationsAndReplayDoNotDoubleCharge(){
        var a=conversations.create(guest);var b=conversations.create(guest);var first=input();
        complete(a.conversation_id(),first);complete(b.conversation_id(),input());
        assertThat(turns.claim(guest,a.conversation_id(),first).claim()).isNull();
        assertThatThrownBy(()->turns.claim(guest,a.conversation_id(),input())).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_RATE_LIMIT"));
        clock.at=clock.at.plusSeconds(60);complete(a.conversation_id(),input());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>?",Long.class,baseline)).isEqualTo(3);
    }
    @Test void hundredTurnsBoundDayAndMidnightVietnamAllowsNextWithoutDeletingHistory(){
        var day=source.atZone(ZoneOffset.UTC).toLocalDate();clock.at=day.atTime(16,0).toInstant(ZoneOffset.UTC);
        var a=conversations.create(guest);
        for(int n=0;n<100;n++){complete(a.conversation_id(),input());clock.at=clock.at.plusSeconds(31);}
        assertThatThrownBy(()->turns.claim(guest,a.conversation_id(),input())).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_DAILY_LIMIT"));
        clock.at=day.atTime(17,0).toInstant(ZoneOffset.UTC);complete(a.conversation_id(),input());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id>?",Long.class,baseline)).isEqualTo(101);
    }
    @Test void expiredFxBlocksUsdWithoutRewritingPublishedPriceAndFixedVndRemainsValid(){
        var id=jdbc.queryForObject("SELECT p.product_id FROM publication_control pc JOIN generation_products gp ON gp.generation_id=pc.active_generation_id JOIN products p ON p.id=gp.product_id JOIN product_revisions r ON r.id=gp.revision_id WHERE r.pricing_mode='USD_DERIVED' AND gp.sellable=TRUE AND p.immediate_disabled=FALSE LIMIT 1",String.class);
        var catalog=new CatalogReadService(jdbc,json,clock);
        clock.at=source.plusSeconds(72*3600);var valid=catalog.detail(id);
        assertThat(valid.availability()).isNotEqualTo("PRICE_UNAVAILABLE");
        clock.at=clock.at.plusSeconds(1);var expired=catalog.detail(id);
        assertThat(expired.availability()).isEqualTo("PRICE_UNAVAILABLE");
        assertThat(expired.effective_price_vnd()).isEqualTo(valid.effective_price_vnd());
        assertThat(VndPricing.unitPrice(VndPricing.Mode.FIXED_VND,null,new java.math.BigDecimal("26000"),null,null,clock.at)).isEqualByComparingTo("26000");
    }
    @Test void sameFxRetainsPendingContentChangesThenReusesExactStagedMapping(){
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=TRUE,last_snapshot_id=(SELECT fx_snapshot_id FROM catalog_generations WHERE id=(SELECT active_generation_id FROM publication_control WHERE id=1)) WHERE id=1");
        // Retained test DB has desired admin products absent from the active
        // M1 snapshot. They must not be discarded merely because FX matches.
        var published=jdbc.queryForMap("SELECT state,active_generation_id,revision FROM publication_control WHERE id=1");
        var snapshots=new FxSnapshotService(jdbc,clock);var first=snapshots.stageLatest().orElseThrow();
        assertThat(first.outcome()).isEqualTo("CREATED_STAGED");
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=TRUE WHERE id=1");
        var stable=counts();var repeated=snapshots.stageLatest().orElseThrow();
        assertThat(repeated.generationId()).isEqualTo(first.generationId());assertThat(repeated.outcome()).isEqualTo("REUSED_STAGED");assertThat(counts()).isEqualTo(stable);
        assertThat(jdbc.queryForMap("SELECT state,active_generation_id,revision FROM publication_control WHERE id=1")).isEqualTo(published);
        assertThat(jdbc.queryForObject("SELECT stage_pending FROM fx_fetch_control WHERE id=1",Boolean.class)).isFalse();
    }
    @Test void unresolvedFifoPreventsRefreshCreatingAFollower(){
        generations.enqueue();
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=TRUE,last_snapshot_id=(SELECT fx_snapshot_id FROM catalog_generations WHERE id=(SELECT active_generation_id FROM publication_control WHERE id=1)) WHERE id=1");
        var stable=counts();assertThat(new FxSnapshotService(jdbc,clock).stageLatest()).isEmpty();assertThat(counts()).isEqualTo(stable);
        assertThat(jdbc.queryForObject("SELECT stage_pending FROM fx_fetch_control WHERE id=1",Boolean.class)).isTrue();
    }
    @Test void providerFailureRetainsSnapshotAndPublicationWithDurableBackoff(){
        jdbc.update("UPDATE fx_fetch_control SET next_attempt_at=? WHERE id=1",LocalDateTime.ofInstant(clock.at,ZoneOffset.UTC));
        var old=jdbc.queryForMap("SELECT last_snapshot_id,last_generation_id FROM fx_fetch_control WHERE id=1");
        var published=jdbc.queryForMap("SELECT state,active_generation_id,revision FROM publication_control WHERE id=1");
        var snapshots=new FxSnapshotService(jdbc,clock);var claim=snapshots.claimDue().orElseThrow();snapshots.fail(claim,"FX_NETWORK_FAILURE");
        assertThat(snapshots.claimDue()).isEmpty();
        assertThat(jdbc.queryForMap("SELECT last_snapshot_id,last_generation_id FROM fx_fetch_control WHERE id=1")).isEqualTo(old);
        assertThat(jdbc.queryForMap("SELECT state,active_generation_id,revision FROM publication_control WHERE id=1")).isEqualTo(published);
        LocalDateTime due=jdbc.queryForObject("SELECT next_attempt_at FROM fx_fetch_control WHERE id=1",(r,n)->r.getObject(1,LocalDateTime.class));
        assertThat(due).isEqualTo(LocalDateTime.ofInstant(clock.at.plusSeconds(3600),ZoneOffset.UTC));
    }
}
