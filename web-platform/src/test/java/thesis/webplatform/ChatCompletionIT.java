package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.*;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.*;
import thesis.webplatform.chat.*;
import thesis.webplatform.chat.ai.AiChatClient;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("db-test")
@Transactional
class ChatCompletionIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired ConversationService conversations;
    @Autowired ChatTurnService turns;
    @Autowired ChatCompletionService completion;
    @Autowired ChatReadService reads;
    @Autowired CatalogReadService catalog;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    ChatOwner owner;
    long generation;
    String version,valid,disabled,outside,inactive,unpriced;
    Map<String,Object> previousPublication;
    final List<Long> ownGenerations=new ArrayList<>();
    @BeforeEach void fixture() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        previousPublication=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        var now=LocalDateTime.now(ZoneOffset.UTC);String address="w12-completion-"+UUID.randomUUID()+"@example.invalid";
        var account=Account.register(address,address,"Synthetic completion owner","not-used-for-login",now);account.verifyEmail(now);account=accounts.saveAndFlush(account);owner=new ChatOwner(new AccountPrincipal(account),null);
        version=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),5,'W12_FIXTURE',UTC_TIMESTAMP(6))",version,"b".repeat(64));
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);ownGenerations.add(generation);
        long category=category("ACTIVE"),pending=category("PENDING");
        valid=product(category,true,true,false);disabled=product(category,true,true,true);outside=product(category,false,true,false);inactive=product(pending,true,true,false);unpriced=product(category,true,false,false);
        jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
    }
    private long category(String state) {
        String id=UUID.randomUUID().toString();String hash=CatalogSourceReader.sha256(id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jdbc.update("INSERT INTO categories(public_id,name,normalized_path,path_hash,state,source,created_by,created_at,updated_at) VALUES(?,?,?,?,?,'ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,"Synthetic category",id,hash,state,owner.account().id());
        long key=jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,id);jdbc.update("INSERT INTO generation_categories(generation_id,category_id) VALUES(?,?)",generation,key);return key;
    }
    private String product(long category,boolean mapped,boolean priced,boolean disabled) {
        String id=UUID.randomUUID().toString();jdbc.update("INSERT INTO products(product_id,source,created_by,immediate_disabled,created_at,updated_at) VALUES(?,'ADMIN',?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,owner.account().id(),disabled);
        long key=jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,id);
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,description,attributes,pricing_mode,fixed_price_vnd,created_at) VALUES(?,1,?,'Original claimed title','Synthetic description',JSON_OBJECT('brand',NULL),'FIXED_VND',25000,UTC_TIMESTAMP(6))",key,category);
        long revision=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=?",Long.class,key);jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",revision,key);
        jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved,stock_version) VALUES(?,3,0,0)",key);
        if(mapped)jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,sellable) VALUES(?,?,?,?,?)",generation,key,revision,priced?25000:null,priced);
        return id;
    }
    private ChatTurnService.Claim claim(){var conversation=conversations.create(owner);return turns.claim(owner,conversation.conversation_id(),new ChatInput(UUID.randomUUID().toString(),"Synthetic input only")).claim();}
    private AiChatClient.Result result(String session,List<AiChatClient.Recommendation> recommendations) {
        return new AiChatClient.Result(session,"Synthetic reply <script>text only</script>",AiChatClient.Action.SEARCH_PRODUCTS,json.createObjectNode().putNull("brand"),recommendations,version,null,false);
    }
    private AiChatClient.Recommendation recommendation(String id){return new AiChatClient.Recommendation(id,null,null,null);}
    private boolean complete(ChatTurnService.Claim claim,AiChatClient.Result result){var now=LocalDateTime.now(ZoneOffset.UTC);return completion.complete(claim,result,now,now,17);}
    @Test void storesActualRankNullableFactsAndClaimedCardsWithoutInventingUnknownProducts() {
        var claim=claim();var expected=List.of(recommendation("UNKNOWN_SOURCE_ID"),new AiChatClient.Recommendation(valid,"near","Synthetic near reason",new java.math.BigDecimal("0.75")),recommendation(disabled),recommendation(outside),recommendation(inactive),recommendation(unpriced));
        var result=result("returned-ai-context",expected);assertThat(complete(claim,result)).isTrue();assertThat(complete(claim,result)).isFalse();
        assertThat(jdbc.queryForList("SELECT validation_state FROM turn_recommendations WHERE turn_id=? ORDER BY returned_rank",String.class,claim.turnId())).containsExactly("UNKNOWN_ID","VALID","DISABLED","NOT_IN_GENERATION","CATEGORY_INACTIVE","PRICE_UNAVAILABLE");
        assertThat(jdbc.queryForList("SELECT returned_rank FROM turn_recommendations WHERE turn_id=? ORDER BY returned_rank",Integer.class,claim.turnId())).containsExactly(1,2,3,4,5,6);
        assertThat(jdbc.queryForObject("SELECT product_id FROM turn_recommendations WHERE turn_id=? AND returned_rank=1",Long.class,claim.turnId())).isNull();
        var card=json.readTree(jdbc.queryForObject("SELECT card_snapshot_json FROM turn_recommendations WHERE turn_id=? AND returned_rank=2",String.class,claim.turnId()));
        assertThat(card.path("title").asString()).isEqualTo("Original claimed title");assertThat(card.path("effective_price_vnd").asString()).isEqualTo("25000");assertThat(card.path("generation_id").asString()).isEqualTo(version);assertThat(card.path("image_url").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id=? AND card_snapshot_json IS NOT NULL",Long.class,claim.turnId())).isEqualTo(1);
        var stored=reads.read(owner,claim.conversationPublicId(),claim.clientTurnId()).result();
        assertThat(stored.actual_count()).isEqualTo(6);assertThat(stored.valid_count()).isEqualTo(1);
        assertThat(stored.recommendations().get(0).returned_rank()).isEqualTo(2);
        assertThat(stored.recommendations().get(0).card().effective_price_vnd()).isEqualTo("25000");
        assertThat(stored.recommendations().get(0).card().title()).isEqualTo("Original claimed title");
        assertThat(jdbc.queryForObject("SELECT reply_safe FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo(result.reply());
        assertThat(jdbc.queryForObject("SELECT mode FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT hard_constraints_json FROM chat_turns WHERE id=?",String.class,claim.turnId())).isNull();
        assertThat(jdbc.queryForObject("SELECT duration_ms FROM chat_turns WHERE id=?",Long.class,claim.turnId())).isEqualTo(17);
        assertThat(jdbc.queryForObject("SELECT ai_session_id FROM conversations WHERE id=?",String.class,claim.conversationId())).isEqualTo("returned-ai-context");
        assertThat(turns.claim(owner,claim.conversationPublicId(),claim.input()).claim()).isNull();
    }
    @Test void newRealReturnedBindingIsRecordedAsAContextBoundaryAndNextClaimUsesIt() {
        var first=claim();assertThat(complete(first,result("first-real-binding",List.of()))).isTrue();
        var second=turns.claim(owner,first.conversationPublicId(),new ChatInput(UUID.randomUUID().toString(),"Synthetic follow up")).claim();
        assertThat(second.aiSessionId()).isEqualTo("first-real-binding");assertThat(second.bindingRevision()).isEqualTo(1);
        assertThat(complete(second,result("new-real-binding",List.of()))).isTrue();
        assertThat(jdbc.queryForObject("SELECT context_changed FROM chat_turns WHERE id=?",Boolean.class,first.turnId())).isFalse();
        assertThat(jdbc.queryForObject("SELECT context_changed FROM chat_turns WHERE id=?",Boolean.class,second.turnId())).isTrue();
        assertThat(jdbc.queryForObject("SELECT ai_session_id FROM conversations WHERE id=?",String.class,first.conversationId())).isEqualTo("new-real-binding");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,first.conversationId())).isEqualTo(2);
    }
    @Test void snapshotStaysAtClaimedRevisionAndGenerationWhenDesiredAndPublishedPointersMove() {
        var claim=claim();long product=jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,valid);
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,attributes,pricing_mode,fixed_price_vnd,created_at) SELECT product_id,2,category_id,'New pending title',attributes,'FIXED_VND',99999,UTC_TIMESTAMP(6) FROM product_revisions WHERE product_id=? AND revision_no=1",product);
        long revision=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=? AND revision_no=2",Long.class,product);jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",revision,product);
        String next=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),0,'W12_FIXTURE',UTC_TIMESTAMP(6))",next,"c".repeat(64));
        long nextId=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,next);ownGenerations.add(nextId);jdbc.update("UPDATE publication_control SET active_generation_id=?,revision=revision+1 WHERE id=1",nextId);
        assertThat(complete(claim,result("returned-context",List.of(recommendation(valid))))).isTrue();
        String before=jdbc.queryForObject("SELECT card_snapshot_json FROM turn_recommendations WHERE turn_id=?",String.class,claim.turnId());var card=json.readTree(before);
        assertThat(card.path("title").asString()).isEqualTo("Original claimed title");assertThat(card.path("effective_price_vnd").asString()).isEqualTo("25000");assertThat(card.path("generation_id").asString()).isEqualTo(version);
        jdbc.update("UPDATE inventory SET on_hand=0 WHERE product_id=?",product);jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE id=?",product);
        assertThat(jdbc.queryForObject("SELECT card_snapshot_json FROM turn_recommendations WHERE turn_id=?",String.class,claim.turnId())).isEqualTo(before);
    }
    @Test void outstandingOldClaimCanFinishDuringSwitchingWithoutOpeningPublication() {
        var claim=claim();String job=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'SWITCHING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",job,generation);
        long jobId=jdbc.queryForObject("SELECT id FROM catalog_sync_jobs WHERE public_id=?",Long.class,job);jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=? WHERE id=1",jobId);
        assertThat(complete(claim,result("returned-context",List.of(recommendation(valid))))).isTrue();assertThat(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)).isEqualTo("SWITCHING");
    }
    @Test void lateSuccessAfterRestartOrRecoveryCannotInsertCardsOrBindNewContext() {
        var first=claim();var replacement=conversations.restart(owner,first.conversationPublicId());assertThat(complete(first,result("late-first",List.of(recommendation(valid))))).isFalse();
        var second=turns.claim(owner,replacement.conversation_id(),new ChatInput(UUID.randomUUID().toString(),"Synthetic second")).claim();assertThat(turns.markUnknown(second)).isTrue();assertThat(complete(second,result("late-second",List.of(recommendation(valid))))).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id IN (?,?)",Long.class,first.turnId(),second.turnId())).isZero();
        assertThat(jdbc.queryForObject("SELECT ai_session_id FROM conversations WHERE id=?",String.class,second.conversationId())).isNull();
    }
    @Test void leaseDeadlineAndWrongMetadataCannotTurnAnExpiredClaimIntoSuccess() {
        var claim=claim();var atDeadline=new ChatCompletionService(jdbc,Clock.fixed(claim.leaseUntil().toInstant(ZoneOffset.UTC),ZoneOffset.UTC),catalog,json);var now=LocalDateTime.now(ZoneOffset.UTC);
        assertThat(atDeadline.complete(claim,result("too-late",List.of(recommendation(valid))),now,now,17)).isFalse();
        var wrong=new AiChatClient.Result("wrong-metadata","Synthetic",AiChatClient.Action.SEARCH_PRODUCTS,json.createObjectNode(),List.of(),UUID.randomUUID().toString(),null,false);
        assertThatThrownBy(()->complete(claim,wrong)).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo("PROCESSING");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id=?",Long.class,claim.turnId())).isZero();
    }
    @Test void reportedSourceErrorKeepsSanitizedReplyAndDoesNotBecomeProviderReadinessEvidence() {
        var claim=claim();var sourceError=new AiChatClient.Result("source-context","Dịch vụ chưa trả được lời phản hồi an toàn.",AiChatClient.Action.SEARCH_PRODUCTS,json.createObjectNode(),List.of(),version,null,true);
        assertThat(complete(claim,sourceError)).isTrue();assertThat(jdbc.queryForObject("SELECT error_code FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo("AI_REPORTED_ERROR");assertThat(jdbc.queryForObject("SELECT source_error_marker FROM chat_turns WHERE id=?",Boolean.class,claim.turnId())).isTrue();
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void leaseExpirationDuringSnapshotWorkRollsBackEveryPartialRecommendation() {
        var claim=claim();var start=claim.leaseUntil().minusSeconds(1);var calls=new java.util.concurrent.atomic.AtomicInteger();
        var advancing=new Clock() {
            @Override public ZoneId getZone(){return ZoneOffset.UTC;}
            @Override public Clock withZone(ZoneId zone){return this;}
            @Override public Instant instant(){return (calls.getAndIncrement()==0?start:claim.leaseUntil()).toInstant(ZoneOffset.UTC);}
        };
        var service=new ChatCompletionService(jdbc,advancing,catalog,json);
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->service.complete(claim,result("returned-context",List.of(recommendation(valid),recommendation("UNKNOWN_SOURCE_ID"))),start,start,17)))
                .isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_LEASE_EXPIRED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id=?",Long.class,claim.turnId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo("PROCESSING");
        assertThat(jdbc.queryForObject("SELECT ai_session_id FROM conversations WHERE id=?",String.class,claim.conversationId())).isNull();
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void failureAfterRecommendationInsertRollsBackResultSnapshotAndBinding() {
        var claim=claim();var now=LocalDateTime.now(ZoneOffset.UTC);
        var fault=new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql,Object...args){if(sql.startsWith("UPDATE chat_turns SET status='COMPLETED'"))throw new IllegalStateException("Injected failure after recommendation insert.");return super.update(sql,args);}
        };
        var failing=new ChatCompletionService(fault,Clock.systemUTC(),catalog,json);
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->failing.complete(claim,result("returned-context",List.of(recommendation(valid),recommendation("UNKNOWN_SOURCE_ID"))),now,now,17))).isInstanceOf(IllegalStateException.class).hasMessage("Injected failure after recommendation insert.");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id=?",Long.class,claim.turnId())).isZero();assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo("PROCESSING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE id=? AND processing_turn_id=? AND ai_session_id IS NULL AND binding_revision=0 AND row_version=1",Long.class,claim.conversationId(),claim.turnId())).isEqualTo(1);
    }
    @AfterEach void removeOnlyOwnCommittedCompletionFixtures() {
        if(TransactionSynchronizationManager.isActualTransactionActive())return;
        jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",previousPublication.get("state"),previousPublication.get("active_generation_id"),previousPublication.get("switching_job_id"),previousPublication.get("revision"));
        long account=owner.account().id();var own=jdbc.queryForList("SELECT id FROM conversations WHERE account_id=?",Long.class,account);jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,previous_conversation_id=NULL,replacement_conversation_id=NULL WHERE account_id=?",account);
        for(long c:own){jdbc.update("DELETE FROM turn_recommendations WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id=?)",c);jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);}
        for(long g:ownGenerations){jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_products WHERE generation_id=?",g);jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",g);jdbc.update("DELETE FROM catalog_generations WHERE id=?",g);}
        for(long p:jdbc.queryForList("SELECT id FROM products WHERE created_by=?",Long.class,account)){jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",p);jdbc.update("DELETE FROM product_revisions WHERE product_id=?",p);jdbc.update("DELETE FROM inventory WHERE product_id=?",p);jdbc.update("DELETE FROM products WHERE id=?",p);}
        jdbc.update("DELETE FROM categories WHERE created_by=?",account);accounts.deleteById(account);
    }
}
