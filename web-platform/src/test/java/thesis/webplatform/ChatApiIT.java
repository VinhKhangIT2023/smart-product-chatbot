package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.chat.*;
import thesis.webplatform.chat.ai.AiChatClient;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class ChatApiIT {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired ConversationService conversations;
    @Autowired ChatTurnService turns;
    @Autowired ChatCompletionService completions;
    @Autowired ChatReadService reads;
    @Autowired ObjectMapper json;
    final List<Long> owners=new ArrayList<>();
    final List<String> guests=new ArrayList<>();
    ChatOwner member,other,admin;
    long generation;
    String version;
    Map<String,Object> publication;
    @BeforeEach void fixture() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        publication=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        member=owner(false);other=owner(false);admin=owner(true);version=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),0,'W12_API_FIXTURE',UTC_TIMESTAMP(6))",version,"e".repeat(64));
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
    }
    private ChatOwner owner(boolean admin) {
        String address="w12-api-"+UUID.randomUUID()+"@example.invalid";var now=LocalDateTime.now(ZoneOffset.UTC);
        var account=Account.register(address,address,"Synthetic API owner","not-used-for-login",now);account.verifyEmail(now);if(admin)account.changeAccess(Account.Role.ADMIN,false,now);
        account=accounts.saveAndFlush(account);owners.add(account.getId());return new ChatOwner(new AccountPrincipal(account),null);
    }
    private String conversation(){return conversations.create(member).conversation_id();}
    private String path(String conversation){return "/api/chat/conversations/"+conversation+"/turns";}
    private ChatInput input(String message){return new ChatInput(UUID.randomUUID().toString(),message);}
    private String body(ChatInput input){return json.writeValueAsString(Map.of("client_turn_id",input.clientTurnId(),"message",input.message()));}
    private ChatTurnService.Claim completed(String conversation,ChatInput input) {
        var claim=turns.claim(member,conversation,input).claim();var now=LocalDateTime.now(ZoneOffset.UTC);
        var result=new AiChatClient.Result("synthetic-api-binding","Synthetic reply <script>text only</script>",AiChatClient.Action.END_SESSION,json.createObjectNode().putNull("brand"),List.of(new AiChatClient.Recommendation("UNKNOWN_SOURCE_ID",null,null,null)),version,null,false);
        assertThat(completions.complete(claim,result,now,now,1)).isTrue();return claim;
    }
    @Test void guestCreateRestartAndReadRequireTheSameSessionAndNeverTransferToLogin() throws Exception {
        mvc.perform(post("/api/chat/conversations")).andExpect(status().isForbidden());
        var created=mvc.perform(post("/api/chat/conversations").with(csrf())).andExpect(status().isCreated()).andExpect(header().string("Cache-Control",containsString("no-store"))).andReturn();
        var session=(MockHttpSession)created.getRequest().getSession(false);var request=new MockHttpServletRequest();request.setSession(session);var owner=ChatOwner.from(null,request,false);guests.add(owner.guestHash());
        String id=json.readTree(created.getResponse().getContentAsString()).path("data").path("conversation_id").asString();
        mvc.perform(get(path(id)).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.data.items.length()").value(0));
        mvc.perform(get(path(id))).andExpect(status().isNotFound());
        var child=mvc.perform(post("/api/chat/conversations/"+id+"/restart").session(session).with(csrf())).andExpect(status().isOk()).andExpect(jsonPath("$.data.previous_conversation_id").isEmpty()).andReturn();
        var result=json.readTree(child.getResponse().getContentAsString()).path("data");mvc.perform(post("/api/chat/conversations/"+id+"/restart").session(session).with(csrf())).andExpect(jsonPath("$.data.conversation_id").value(result.path("conversation_id").asString()));
        mvc.perform(get(path(id)).session(session)).andExpect(jsonPath("$.data.conversation_state").value("REPLACED"));
        mvc.perform(get(path(id)).session(session).with(user(member.account()))).andExpect(status().isNotFound());
        // MockMvc saves that authentication in the same session, just as a login does. It must stay a member request.
        mvc.perform(post("/api/chat/conversations/"+id+"/restart").session(session).with(csrf())).andExpect(status().isNotFound());
        session.invalidate();mvc.perform(get(path(id))).andExpect(status().isNotFound());
    }
    @Test void memberAdminAndCachedRevocationCannotReadOrRestartAnotherOwnersHistory() throws Exception {
        String conversation=conversation();var input=input("Synthetic owner history");completed(conversation,input);
        for(var owner:List.of(other,admin)) {
            mvc.perform(get(path(conversation)).with(user(owner.account()))).andExpect(status().isNotFound());
            mvc.perform(get(path(conversation)+"/"+input.clientTurnId()).with(user(owner.account()))).andExpect(status().isNotFound());
            mvc.perform(post("/api/chat/conversations/"+conversation+"/restart").with(user(owner.account())).with(csrf())).andExpect(status().isNotFound());
        }
        mvc.perform(get(path(conversation)).with(user(member.account()))).andExpect(status().isOk());jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",member.account().id());
        mvc.perform(get(path(conversation)).servletPath(path(conversation)).with(user(member.account()))).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("SESSION_EXPIRED"));
    }
    @Test void disabledProviderReplayAndPollDoNotCreateAnotherTurnOrLoseItsStableRequestId() throws Exception {
        String conversation=conversation();var input=input("Synthetic replay");var accepted=turns.claim(member,conversation,input);
        jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content(body(input))).andExpect(status().isAccepted()).andExpect(jsonPath("$.request_id").value(accepted.turn().request_id())).andExpect(jsonPath("$.data.result").isEmpty());
        turns.markUnknown(accepted.claim());
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content(body(input))).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNKNOWN"));
        mvc.perform(get(path(conversation)+"/"+input.clientTurnId()).with(user(member.account()))).andExpect(status().isOk()).andExpect(jsonPath("$.data.error_code").value("AI_RESULT_UNKNOWN")).andExpect(jsonPath("$.data.result").isEmpty());
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content(body(new ChatInput(input.clientTurnId(),"Different")))).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("TURN_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,accepted.claim().conversationId())).isEqualTo(1);
    }
    @Test void completedDtoKeepsUnknownActualCountWithoutFakeCardOrPrivateBinding() throws Exception {
        String conversation=conversation();var input=input("Synthetic input <script>text only</script>");var claim=completed(conversation,input);
        mvc.perform(get(path(conversation)+"/"+input.clientTurnId()).with(user(member.account()))).andExpect(status().isOk()).andExpect(header().string("Cache-Control",containsString("no-store"))).andExpect(jsonPath("$.data.result.actual_count").value(1)).andExpect(jsonPath("$.data.result.valid_count").value(0)).andExpect(jsonPath("$.data.result.recommendations.length()").value(0)).andExpect(jsonPath("$.data.result.slots.brand").isEmpty()).andExpect(jsonPath("$.data.result.action").value("END_SESSION")).andExpect(jsonPath("$.data.ai_session_id").doesNotExist()).andExpect(jsonPath("$.data.worker_claim_id").doesNotExist());
        var serialized=json.writeValueAsString(reads.read(member,conversation,input.clientTurnId()));assertThat(serialized).doesNotContain("synthetic-api-binding",claim.workerClaimId(),"UNKNOWN_SOURCE_ID","returned_payload_safe","input_hash");
        assertThat(reads.read(member,conversation,input.clientTurnId()).toString()).doesNotContain(input.message());
        var next=turns.claim(member,conversation,input("Synthetic after END_SESSION"));assertThat(next.claim()).isNotNull();
    }
    @Test void strictJsonByteBoundsAndUnicodeEscapesRejectOnlyInvalidInputBeforeProvider() throws Exception {
        String conversation=conversation();var input=input("Synthetic input");String valid=body(input);
        for(String invalid:List.of("{}",valid+"{}",valid.replace("\"message\":","\"extra\":1,\"message\":"),"{\"client_turn_id\":\""+input.clientTurnId()+"\",\"message\":\"a\",\"message\":\"b\"}",body(input("🍚".repeat(2000))) .replace("🍚","🍚🍚"),"{\"client_turn_id\":\""+input.clientTurnId()+"\",\"message\":\"\\ud800\"}")) {
            mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content(invalid)).andExpect(status().isUnprocessableEntity());
        }
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("text/plain").content(valid)).andExpect(status().isUnsupportedMediaType());
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content("x".repeat(32769))).andExpect(status().is(413));
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content(new byte[]{(byte)0xc3,(byte)0x28})).andExpect(status().isUnprocessableEntity());
        String escaped="{\"client_turn_id\":\""+input.clientTurnId()+"\",\"message\":\""+"\\ud83c\\udf5a".repeat(2000)+"\"}";
        mvc.perform(post(path(conversation)).with(user(member.account())).with(csrf()).contentType("application/json").content(escaped)).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("AI_UNAVAILABLE"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=(SELECT id FROM conversations WHERE public_id=?)",Long.class,conversation)).isZero();
    }
    @Test void pagedHistoryPreservesBigintStringsAndNeverUsesCurrentPublicationAsAReadGate() throws Exception {
        String conversation=conversation();jdbc.update("UPDATE conversations SET next_turn_no=9007199254740993 WHERE public_id=?",conversation);
        for(int i=0;i<3;i++)completed(conversation,input("Synthetic history "+i));jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        mvc.perform(get(path(conversation)).with(user(member.account())).param("limit","1")).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].turn_no").value("9007199254740993")).andExpect(jsonPath("$.data.next_after_turn_no").value("9007199254740993"));
        mvc.perform(get(path(conversation)).with(user(member.account())).param("after_turn_no","9007199254740993").param("limit","2")).andExpect(jsonPath("$.data.items.length()").value(2)).andExpect(jsonPath("$.data.items[0].turn_no").value("9007199254740994")).andExpect(jsonPath("$.data.next_after_turn_no").isEmpty());
        for(var invalid:Map.of("limit","51","after_turn_no","9223372036854775808","unknown","x").entrySet())mvc.perform(get(path(conversation)).with(user(member.account())).param(invalid.getKey(),invalid.getValue())).andExpect(status().isUnprocessableEntity());
    }
    @Test void pageCsrfAndDefaultDenyKeepChatGuestScopeNarrow() throws Exception {
        mvc.perform(get("/chat")).andExpect(status().isOk()).andExpect(header().string("Cache-Control",containsString("no-store"))).andExpect(content().string(containsString("data-available=\"false\""))).andExpect(content().string(containsString("Tư vấn chưa sẵn sàng"))).andExpect(content().string(containsString("id=\"chat-csrf\"")));
        mvc.perform(get("/js/chat.js")).andExpect(status().isOk());mvc.perform(get("/api/chat/export").with(user(member.account()))).andExpect(status().isForbidden());
        String conversation=conversation();mvc.perform(post(path(conversation)).with(user(member.account())).contentType("application/json").content(body(input("Synthetic csrf")))).andExpect(status().isForbidden());
        mvc.perform(post("/api/chat/conversations").with(user(member.account())).with(csrf()).content("{}")).andExpect(status().isUnprocessableEntity());
        mvc.perform(delete("/api/chat/conversations/"+conversation).with(user(member.account())).with(csrf())).andExpect(status().isForbidden());
    }
    @AfterEach void removeOnlyOwnCommittedFixtures() {
        jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",publication.get("state"),publication.get("active_generation_id"),publication.get("switching_job_id"),publication.get("revision"));
        for(long account:owners)remove("account_id=?",account);for(String guest:guests)remove("guest_session_hash=?",guest);
        jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);for(long account:owners)accounts.deleteById(account);
    }
    private void remove(String scope,Object owner) {
        var own=jdbc.queryForList("SELECT id FROM conversations WHERE "+scope,Long.class,owner);jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,previous_conversation_id=NULL,replacement_conversation_id=NULL WHERE "+scope,owner);
        for(long c:own){jdbc.update("DELETE FROM turn_recommendations WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id=?)",c);jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);}
    }
}
