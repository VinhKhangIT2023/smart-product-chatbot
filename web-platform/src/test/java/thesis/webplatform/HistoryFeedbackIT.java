package thesis.webplatform;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.chat.*;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Explicit synthetic history snapshots in the separate DB; no AI/provider or real chat. */
@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class HistoryFeedbackIT {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired ConversationService conversations;
    @Autowired ConversationHistoryService history;
    @Autowired ProductFeedbackService feedback;
    @Autowired ChatReadService reads;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    final List<Long> accountIds=new ArrayList<>();
    final List<String> guestHashes=new ArrayList<>();
    ChatOwner member,other,admin;
    long generation;
    record Fixture(String conversation,String client,long turn,String product) {}
    @BeforeEach void fixture() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        member=owner(false);other=owner(false);admin=owner(true);
        String version=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,product_count,schema_version,created_at) VALUES(?,'STAGED',0,'W13_SYNTHETIC_HISTORY',UTC_TIMESTAMP(6))",version);
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);
    }
    private ChatOwner owner(boolean admin) {
        String address="w13-"+UUID.randomUUID()+"@example.invalid";var now=LocalDateTime.now(ZoneOffset.UTC);
        var account=Account.register(address,address,"Synthetic history owner","not-used-for-login",now);account.verifyEmail(now);
        if(admin)account.changeAccess(Account.Role.ADMIN,false,now);account=accounts.saveAndFlush(account);accountIds.add(account.getId());return new ChatOwner(new AccountPrincipal(account),null);
    }
    private Fixture stored(ChatOwner owner,boolean card) {
        String conversation=conversations.create(owner).conversation_id(),client=UUID.randomUUID().toString(),product="W13_SYNTHETIC_RETURNED";
        long c=jdbc.queryForObject("SELECT id FROM conversations WHERE public_id=?",Long.class,conversation);
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,reply_safe,status,binding_revision,requested_generation_id,returned_generation_id,allowed_pricing_modes,returned_ai_session_id,action,slots_json,context_changed,source_error_marker,received_at,completed_at) VALUES(?,?,1,?,'Synthetic stored message',?,'Synthetic stored reply','COMPLETED',0,?,?,JSON_ARRAY('FIXED_VND'),'synthetic-history-binding','SEARCH_PRODUCTS',JSON_OBJECT('brand',NULL),FALSE,FALSE,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",c,client,UUID.randomUUID().toString(),"a".repeat(64),generation,generation);
        long turn=jdbc.queryForObject("SELECT id FROM chat_turns WHERE conversation_id=? AND client_turn_id=?",Long.class,c,client);
        // A stored card fixture exercises historical reads, not the W12 card/publication acceptance gate.
        String snapshot=card?"{\"product_id\":\""+product+"\",\"title\":\"Synthetic historical <script> text\",\"category_path\":\"Synthetic category\",\"attributes\":{},\"images\":[],\"effective_price_vnd\":\"25000\",\"pricing_mode\":\"FIXED_VND\",\"availability\":\"AVAILABLE\"}":null;
        jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,returned_payload_safe,card_snapshot_json,validation_state) VALUES(?,1,?,JSON_OBJECT(),?,?)",turn,product,snapshot,card?"VALID":"UNKNOWN_ID");
        return new Fixture(conversation,client,turn,product);
    }
    private ProductFeedbackService.Feedback save(ChatOwner owner,Fixture f,boolean choice){return feedback.save(owner,f.conversation(),f.client(),f.product(),choice);}
    private String endpoint(Fixture f){return "/api/chat/conversations/"+f.conversation()+"/turns/"+f.client()+"/feedback/"+f.product();}
    private void missing(Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(404));}
    @Test void sameChoiceIsIdempotentAndChangedChoiceUpdatesOnlyOneTarget() {
        var f=stored(member,false);assertThat(save(member,f,true).suitable()).isTrue();var old=LocalDateTime.of(2001,1,1,0,0);
        jdbc.update("UPDATE product_feedback SET updated_at=? WHERE turn_id=?",old,f.turn());
        assertThat(save(member,f,true).updated_at()).isEqualTo(old);assertThat(save(member,f,false).updated_at()).isAfter(old);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,f.turn())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE product_id=?",Long.class,f.product())).isZero();
    }
    @Test void foreignOwnerAdminForeignTurnAndUnreturnedIdsAreRejectedWithoutWrites() {
        var f=stored(member,false);var different=stored(other,false);
        missing(()->save(other,f,true));missing(()->save(admin,f,true));
        missing(()->feedback.save(member,f.conversation(),different.client(),f.product(),true));
        missing(()->feedback.save(member,f.conversation(),f.client(),"NOT_RETURNED",true));
        missing(()->feedback.save(member,f.conversation(),f.client().toUpperCase(Locale.ROOT),f.product(),true));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id IN (?,?)",Long.class,f.turn(),different.turn())).isZero();
    }
    @Test void duplicateRanksShareOneChoiceAndHistoricalCardsNeverUseCurrentCatalog() {
        var f=stored(member,true);String before=jdbc.queryForObject("SELECT card_snapshot_json FROM turn_recommendations WHERE turn_id=?",String.class,f.turn());
        jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,returned_payload_safe,card_snapshot_json,validation_state) SELECT turn_id,2,returned_product_id,returned_payload_safe,card_snapshot_json,validation_state FROM turn_recommendations WHERE turn_id=?",f.turn());
        assertThat(reads.read(member,f.conversation(),f.client()).result().recommendations()).allMatch(r->r.suitable()==null);
        save(member,f,false);var read=reads.read(member,f.conversation(),f.client());
        assertThat(read.result().actual_count()).isEqualTo(2);assertThat(read.result().recommendations()).allMatch(r->Boolean.FALSE.equals(r.suitable())&&r.card().effective_price_vnd().equals("25000"));
        assertThat(jdbc.queryForList("SELECT card_snapshot_json FROM turn_recommendations WHERE turn_id=?",String.class,f.turn())).containsOnly(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,f.turn())).isEqualTo(1);
    }
    @Test void feedbackForDisabledProductsUsesTheActualStoredTarget() {
        var f=stored(member,false);jdbc.update("INSERT INTO products(product_id,source,created_by,immediate_disabled,created_at,updated_at) VALUES(?,'ADMIN',?,TRUE,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",f.product(),member.account().id());
        try {assertThat(save(member,f,true).suitable()).isTrue();assertThat(jdbc.queryForObject("SELECT immediate_disabled FROM products WHERE product_id=?",Boolean.class,f.product())).isTrue();}
        finally {jdbc.update("DELETE FROM products WHERE product_id=? AND created_by=?",f.product(),member.account().id());}
    }
    @Test void twoCommittedRequestsSerializeWithoutDuplicateRows() throws Exception {
        var f=stored(member,false);var ready=new CountDownLatch(2);var go=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(()->{ready.countDown();if(!go.await(5,TimeUnit.SECONDS))throw new IllegalStateException("Fixture start timed out");return save(member,f,true);});
            var b=pool.submit(()->{ready.countDown();if(!go.await(5,TimeUnit.SECONDS))throw new IllegalStateException("Fixture start timed out");return save(member,f,false);});
            assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();go.countDown();a.get(10,TimeUnit.SECONDS);b.get(10,TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,f.turn())).isEqualTo(1);
        }finally {go.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
    }
    @Test void outerRollbackLeavesNoFeedback() {
        var f=stored(member,false);new TransactionTemplate(transactions).executeWithoutResult(tx->{save(member,f,true);tx.setRollbackOnly();});
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,f.turn())).isZero();
    }
    @Test void currentAccountRevocationProtectsHistoryAndFeedback() {
        var f=stored(member,false);jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",member.account().id());
        for(Runnable action:List.<Runnable>of(()->history.list(member,0),()->save(member,f,true)))assertThatThrownBy(action::run).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(401));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,f.turn())).isZero();
    }
    @Test void memberHistoryIsPagedOrderedAndNeverIncludesGuestOtherOrAdminOwnership() {
        var guest=ChatOwner.from(null,new MockHttpServletRequest(),true);guestHashes.add(guest.guestHash());conversations.create(guest);conversations.create(other);conversations.create(admin);
        var own=new ArrayList<String>();for(int i=0;i<21;i++)own.add(conversations.create(member).conversation_id());
        var first=history.list(member,0);assertThat(first.total()).isEqualTo("21");assertThat(first.hasNext()).isTrue();assertThat(first.items()).hasSize(20);assertThat(first.items().get(0).conversation_id()).isEqualTo(own.get(20));
        assertThat(history.list(member,1).items()).extracting(ConversationHistoryService.Item::conversation_id).containsExactly(own.get(0));
        assertThat(history.list(admin,0).total()).isEqualTo("1");assertThat(history.list(member,2).items()).isEmpty();
        assertThatThrownBy(()->history.list(guest,0)).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(401));
    }
    @Test void htmlHistoryRequiresLoginDistinguishesEmptyAndErrorsAndEscapesContent() throws Exception {
        mvc.perform(get("/account/conversations")).andExpect(status().isUnauthorized());
        mvc.perform(get("/account/conversations").with(user(member.account()))).andExpect(status().isOk()).andExpect(header().string("Cache-Control",containsString("no-store"))).andExpect(content().string(containsString("Chưa có cuộc tư vấn")));
        var f=stored(member,true);mvc.perform(get("/account/conversations").with(user(member.account()))).andExpect(status().isOk()).andExpect(content().string(containsString(f.conversation()))).andExpect(content().string(org.hamcrest.Matchers.not(containsString("Synthetic stored message"))));
        mvc.perform(get("/account/conversations").with(user(other.account()))).andExpect(content().string(org.hamcrest.Matchers.not(containsString(f.conversation()))));
        for(String invalid:List.of("-1","1000001","x"))mvc.perform(get("/account/conversations").with(user(member.account())).param("page",invalid)).andExpect(status().isUnprocessableEntity()).andExpect(content().string(containsString("Tham số đọc hội thoại")));
        mvc.perform(get("/account/conversations").with(user(member.account())).param("account_id","1")).andExpect(status().isUnprocessableEntity());
    }
    @Test void feedbackHttpEnforcesCsrfStrictBooleanOwnerAndNoAdditionalFields() throws Exception {
        var f=stored(member,false);mvc.perform(put(endpoint(f)).with(user(member.account())).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isForbidden());
        for(String body:List.of("{}","{\"suitable\":null}","{\"suitable\":1}","{\"suitable\":\"true\"}","{\"suitable\":true,\"reason\":\"x\"}","{\"suitable\":true,\"suitable\":false}","{\"suitable\":true}{}"))mvc.perform(put(endpoint(f)).with(user(member.account())).with(csrf()).contentType("application/json").content(body)).andExpect(status().isUnprocessableEntity());
        mvc.perform(put(endpoint(f)).with(user(member.account())).with(csrf()).contentType("text/plain").content("{\"suitable\":true}")).andExpect(status().isUnsupportedMediaType());
        for(var owner:List.of(other,admin))mvc.perform(put(endpoint(f)).with(user(owner.account())).with(csrf()).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isNotFound());
        mvc.perform(put(endpoint(f)).with(user(member.account())).with(csrf()).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isOk()).andExpect(header().string("Cache-Control",containsString("no-store"))).andExpect(jsonPath("$.data.suitable").value(true));
        mvc.perform(put(endpoint(f)).with(user(member.account())).with(csrf()).contentType("application/json").content("{\"suitable\":false}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.suitable").value(false));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",Long.class,f.turn())).isEqualTo(1);
    }
    @Test void guestFeedbackCannotTransferToLoginOrAnotherSession() throws Exception {
        var session=new MockHttpSession();var request=new MockHttpServletRequest();request.setSession(session);var guest=ChatOwner.from(null,request,true);guestHashes.add(guest.guestHash());var f=stored(guest,false);
        mvc.perform(put(endpoint(f)).session(session).with(csrf()).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isOk());
        mvc.perform(put(endpoint(f)).with(csrf()).contentType("application/json").content("{\"suitable\":false}")).andExpect(status().isNotFound());
        mvc.perform(put(endpoint(f)).session(session).with(user(member.account())).with(csrf()).contentType("application/json").content("{\"suitable\":false}")).andExpect(status().isNotFound());
        session.invalidate();mvc.perform(put(endpoint(f)).with(csrf()).contentType("application/json").content("{\"suitable\":false}")).andExpect(status().isNotFound());
        assertThat(history.list(member,0).items()).isEmpty();assertThat(jdbc.queryForObject("SELECT suitable FROM product_feedback WHERE turn_id=?",Boolean.class,f.turn())).isTrue();
    }
    @Test void restartKeepsHistorySnapshotsAndPreviousLinkWithoutCallingAi() {
        var f=stored(member,true);save(member,f,false);var child=conversations.restart(member,f.conversation());
        assertThat(child.previous_conversation_id()).isEqualTo(f.conversation());assertThat(history.list(member,0).total()).isEqualTo("2");
        assertThat(reads.list(member,child.conversation_id(),0,20).previous_conversation_id()).isEqualTo(f.conversation());
        var old=reads.list(member,f.conversation(),0,20);assertThat(old.conversation_state()).isEqualTo("REPLACED");assertThat(old.replacement_conversation_id()).isEqualTo(child.conversation_id());
        assertThat(old.items().get(0).result().recommendations().get(0).suitable()).isFalse();assertThat(save(member,f,true).suitable()).isTrue();
    }
    @Test void feedbackConstraintsRejectDuplicateInvalidBooleanAndMissingTurn() {
        var f=stored(member,false);save(member,f,true);
        assertThatThrownBy(()->jdbc.update("INSERT INTO product_feedback(turn_id,returned_product_id,suitable,updated_at) VALUES(?,?,TRUE,UTC_TIMESTAMP(6))",f.turn(),f.product())).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE product_feedback SET suitable=2 WHERE turn_id=?",f.turn())).isInstanceOf(org.springframework.jdbc.UncategorizedSQLException.class);
        assertThatThrownBy(()->jdbc.update("INSERT INTO product_feedback(turn_id,returned_product_id,suitable,updated_at) VALUES(-1,'X',TRUE,UTC_TIMESTAMP(6))")).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }
    @AfterEach void removeOnlyOwnCommittedFixtures() {
        for(long account:accountIds)remove("account_id=?",account);for(String guest:guestHashes)remove("guest_session_hash=?",guest);
        jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);for(long account:accountIds)accounts.deleteById(account);
    }
    private void remove(String scope,Object key) {
        var own=jdbc.queryForList("SELECT id FROM conversations WHERE "+scope,Long.class,key);
        jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,previous_conversation_id=NULL,replacement_conversation_id=NULL WHERE "+scope,key);
        for(long c:own) {
            jdbc.update("DELETE FROM product_feedback WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id=?)",c);
            jdbc.update("DELETE FROM turn_recommendations WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id=?)",c);
            jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);
        }
    }
}
