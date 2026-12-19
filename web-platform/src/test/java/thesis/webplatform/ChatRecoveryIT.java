package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import thesis.webplatform.chat.*;
import thesis.webplatform.chat.ai.AiChatClient;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties="thesis.chat.recovery-enabled=true")
@ActiveProfiles("db-test")
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
class ChatRecoveryIT {
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired ConversationService conversations;
    @Autowired ChatTurnService turns;
    ChatOwner guest;
    long generation;
    Map<String,Object> publication;
    @Test void scheduledRecoveryRunsWithoutGmailOrAiAndOnlyExpiresTheOldClaim() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        assertThat(context.getBeansOfType(AiChatClient.class)).isEmpty();assertThat(context.getBeansOfType(ChatRecoveryWorker.class)).hasSize(1);
        assertThat(context.getEnvironment().getProperty("thesis.mail.worker-enabled")).isEqualTo("false");
        publication=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        guest=ChatOwner.from(null,new MockHttpServletRequest(),true);String version=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),0,'W12_RECOVERY_FIXTURE',UTC_TIMESTAMP(6))",version,"d".repeat(64));
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
        var oldConversation=conversations.create(guest);var old=turns.claim(guest,oldConversation.conversation_id(),new ChatInput(UUID.randomUUID().toString(),"Synthetic expired scheduler fixture")).claim();
        var freshConversation=conversations.create(guest);var fresh=turns.claim(guest,freshConversation.conversation_id(),new ChatInput(UUID.randomUUID().toString(),"Synthetic unexpired scheduler fixture")).claim();
        jdbc.update("UPDATE chat_turns SET lease_until=UTC_TIMESTAMP(6)-INTERVAL 1 SECOND WHERE id=?",old.turnId());
        await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(turns.read(guest,old.conversationPublicId(),old.clientTurnId()).status()).isEqualTo("UNKNOWN"));
        assertThat(turns.read(guest,fresh.conversationPublicId(),fresh.clientTurnId()).status()).isEqualTo("PROCESSING");
        assertThat(conversations.read(guest,old.conversationPublicId()).state()).isEqualTo("CONTEXT_LOST");assertThat(turns.recoverExpired(old.conversationId())).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id IN (SELECT id FROM conversations WHERE guest_session_hash=?) AND ai_started_at IS NULL AND ai_finished_at IS NULL AND duration_ms IS NULL",Long.class,guest.guestHash())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT binding_revision FROM conversations WHERE id=?",Long.class,old.conversationId())).isEqualTo(1);
    }
    @AfterEach void removeOnlyOwnedFixtures() {
        if(guest==null)return;
        jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",publication.get("state"),publication.get("active_generation_id"),publication.get("switching_job_id"),publication.get("revision"));
        var own=jdbc.queryForList("SELECT id FROM conversations WHERE guest_session_hash=?",Long.class,guest.guestHash());jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,previous_conversation_id=NULL,replacement_conversation_id=NULL WHERE guest_session_hash=?",guest.guestHash());
        for(long c:own){jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);}
        jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);
    }
}
