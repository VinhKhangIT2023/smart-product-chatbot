package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.transaction.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.account.*;
import thesis.webplatform.chat.*;
import thesis.webplatform.statistics.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Beside retained M1: synthetic rows live only inside the test rollback.
 * No publication reset, committed seed, cleanup/delete, HTTP AI or provider.
 */
@SpringBootTest @ActiveProfiles("db-test") @Transactional
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class HistoryStatisticsM8PreservedIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired ConversationHistoryService history;
    @Autowired ChatReadService reads;
    @Autowired ProductFeedbackService feedback;
    @Autowired StatisticsService statistics;
    @Autowired MockMvc mvc;
    AccountPrincipal member,other,admin;
    long generation,conversation,turn;
    String conversationId,client,product;
    final LocalDateTime at=LocalDateTime.of(2000,2,29,12,0);
    Map<String,List<String>> before;

    @BeforeTransaction void retainedBaseline(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        before=retained();
    }
    @AfterTransaction void allRetainedRowsStillMatch(){assertThat(retained()).isEqualTo(before);}
    Map<String,List<String>> retained(){
        var result=new LinkedHashMap<String,List<String>>();
        for(String table:List.of("conversations","chat_turns","turn_recommendations","product_feedback","carts","cart_items","checkout_quotes","orders","order_items","stock_reservations","reservation_items","payment_attempts","payment_query_jobs","payment_events","stock_movements","inventory","catalog_sync_jobs","publication_control")){
            var columns=jdbc.queryForList("SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? ORDER BY ORDINAL_POSITION",String.class,table);
            String names=String.join(",",columns.stream().map(c->"`"+c+"`").toList());
            String key=columns.contains("id")?"id":"product_id";
            result.put(table,jdbc.queryForList("SELECT SHA2(CAST(JSON_ARRAY("+names+") AS CHAR CHARACTER SET utf8mb4),256) FROM `"+table+"` ORDER BY `"+key+"`",String.class));
        }
        result.put("account_flags",jdbc.queryForList("SELECT SHA2(CAST(JSON_ARRAY(id,public_id,role,locked,must_change_password,security_revision,email_verified_at) AS CHAR),256) FROM accounts ORDER BY id",String.class));
        result.put("product_flags",jdbc.queryForList("SELECT SHA2(CAST(JSON_ARRAY(id,immediate_disabled,desired_revision_id) AS CHAR),256) FROM products ORDER BY id",String.class));
        return result;
    }
    @BeforeEach void fixture(){
        member=actor("MEMBER");other=actor("MEMBER");admin=actor("ADMIN");
        generation=number("SELECT active_generation_id FROM publication_control WHERE id=1 AND state='AVAILABLE'");
        product=jdbc.queryForObject("SELECT product_id FROM products ORDER BY id LIMIT 1",String.class);
        conversationId=UUID.randomUUID().toString();client=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO conversations(public_id,account_id,state,created_at,updated_at) VALUES(?,?,'ACTIVE',?,?)",conversationId,member.id(),at,at);
        conversation=number("SELECT id FROM conversations WHERE public_id=?",conversationId);
        turn=storedTurn(conversation,client,1,"COMPLETED",at,10L,null);
        recommendation(turn,1,product,true);
    }
    AccountPrincipal actor(String role){
        String id=UUID.randomUUID().toString(),email=id+"@example.invalid";
        jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,email_verified_at,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'M8 rollback fixture','not-a-login-password',?,UTC_TIMESTAMP(6),FALSE,FALSE,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,email,email,role);
        return new AccountPrincipal(accounts.findByEmailLogin(email).orElseThrow());
    }
    long number(String sql,Object...args){return jdbc.queryForObject(sql,Long.class,args);}
    ChatOwner own(){return new ChatOwner(member,null);}
    String endpoint(){return "/api/chat/conversations/"+conversationId+"/turns/"+client+"/feedback/"+product;}
    long storedTurn(long c,String key,int no,String state,LocalDateTime received,Long duration,String error){
        boolean complete=state.equals("COMPLETED"),processing=state.equals("PROCESSING");
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,reply_safe,status,worker_claim_id,lease_until,binding_revision,requested_generation_id,returned_generation_id,allowed_pricing_modes,returned_ai_session_id,action,slots_json,context_changed,source_error_marker,error_code,received_at,completed_at,duration_ms) VALUES(?,?,?,?,?,?,?,?,?,?,0,?,?,JSON_ARRAY('FIXED_VND'),?,?,?,?,?,?,?,?,?)",
            c,key,no,UUID.randomUUID().toString(),"Synthetic M8 input","a".repeat(64),complete?"Synthetic M8 reply":null,state,processing?UUID.randomUUID().toString():null,processing?received.plusMinutes(2):null,generation,complete?generation:null,complete?"synthetic-m8-binding":null,complete?"SEARCH_PRODUCTS":null,complete?"{}":null,complete?false:null,complete?error!=null:null,error,received,processing?null:received.plusSeconds(1),duration);
        return number("SELECT id FROM chat_turns WHERE conversation_id=? AND client_turn_id=?",c,key);
    }
    void recommendation(long t,int rank,String id,boolean valid){
        String snapshot="{\"product_id\":\""+id+"\",\"title\":\"Synthetic M8 <script> card\",\"category_path\":\"Fixture\",\"attributes\":{},\"images\":[],\"effective_price_vnd\":\"25000\",\"pricing_mode\":\"FIXED_VND\",\"availability\":\"AVAILABLE\"}";
        jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,returned_payload_safe,card_snapshot_json,validation_state) VALUES(?,?,?,JSON_OBJECT(),?,?)",t,rank,id,valid?snapshot:null,valid?"VALID":"UNKNOWN_ID");
    }
    void chatError(int status,Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(status));}

    @Test void historyOwnerGuestAdminAndStoredSnapshotRemainDistinct(){
        assertThat(history.list(own(),0).items()).extracting(ConversationHistoryService.Item::conversation_id).containsExactly(conversationId);
        assertThat(history.list(new ChatOwner(admin,null),0).items()).isEmpty();
        assertThat(history.list(own(),1).items()).isEmpty();
        chatError(401,()->history.list(new ChatOwner(null,"a".repeat(64)),0));
        for(var actor:List.of(other,admin))chatError(404,()->reads.list(new ChatOwner(actor,null),conversationId,0,20));
        chatError(404,()->reads.list(new ChatOwner(null,"b".repeat(64)),conversationId,0,20));
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);
        var result=reads.list(own(),conversationId,0,20).items().get(0).result();
        assertThat(result.recommendations().get(0).card().effective_price_vnd()).isEqualTo("25000");
        assertThat(feedback.save(own(),conversationId,client,product,true).suitable()).isTrue();
    }
    @Test void sameChoiceKeepsTimestampAndChangedChoiceKeepsOneRowAndDuplicateRanks(){
        recommendation(turn,2,product,true);
        var firstService=new ProductFeedbackService(jdbc,Clock.fixed(at.toInstant(ZoneOffset.UTC),ZoneOffset.UTC));
        var laterService=new ProductFeedbackService(jdbc,Clock.fixed(at.plusMinutes(1).toInstant(ZoneOffset.UTC),ZoneOffset.UTC));
        var first=firstService.save(own(),conversationId,client,product,true);long id=number("SELECT id FROM product_feedback WHERE turn_id=?",turn);
        assertThat(laterService.save(own(),conversationId,client,product,true)).isEqualTo(first);
        var changed=laterService.save(own(),conversationId,client,product,false);
        assertThat(changed.updated_at()).isAfter(first.updated_at());
        assertThat(number("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",turn)).isEqualTo(1);
        assertThat(number("SELECT id FROM product_feedback WHERE turn_id=?",turn)).isEqualTo(id);
        assertThat(reads.list(own(),conversationId,0,20).items().get(0).result().recommendations()).allMatch(r->Boolean.FALSE.equals(r.suitable()));
    }
    @Test void csrfStrictBooleanActualTargetAndForeignOwnerAreEnforced()throws Exception{
        var before=number("SELECT COUNT(*) FROM product_feedback");
        mvc.perform(put(endpoint()).with(user(member)).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isForbidden());
        for(String body:List.of("{}","{\"suitable\":1}","{\"suitable\":\"true\"}","{\"suitable\":null}","{\"suitable\":true,\"extra\":1}","{\"suitable\":true,\"suitable\":false}","{\"suitable\":true}{}"))
            mvc.perform(put(endpoint()).with(user(member)).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isUnprocessableEntity());
        for(var actor:List.of(other,admin))mvc.perform(put(endpoint()).with(user(actor)).with(csrf().asHeader()).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isNotFound());
        mvc.perform(put(endpoint()+"_NOT_RETURNED").with(user(member)).with(csrf().asHeader()).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isNotFound());
        assertThat(number("SELECT COUNT(*) FROM product_feedback")).isEqualTo(before);
        mvc.perform(put(endpoint()).with(user(member)).with(csrf().asHeader()).contentType("application/json").content("{\"suitable\":false}")).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(jsonPath("$.data.suitable").value(false));
    }
    @Test void staleRevisionRoleLockedVerifiedAndForcedStatesAreReadFromSql(){
        for(String assignment:List.of("security_revision=security_revision+1","role='ADMIN'","locked=TRUE","email_verified_at=NULL","must_change_password=TRUE")){
            jdbc.update("UPDATE accounts SET "+assignment+" WHERE id=?",member.id());
            chatError(401,()->feedback.save(own(),conversationId,client,product,true));
            jdbc.update("UPDATE accounts SET security_revision=0,role='MEMBER',locked=FALSE,email_verified_at=UTC_TIMESTAMP(6),must_change_password=FALSE WHERE id=?",member.id());
        }
        jdbc.update("UPDATE accounts SET must_change_password=TRUE WHERE id=?",member.id());
        accounts.flush();
        chatError(401,()->history.list(own(),0));
        assertThat(number("SELECT COUNT(*) FROM product_feedback WHERE turn_id=?",turn)).isZero();
    }
    @Test void uniqueCurrentFeedbackCohortRawRanksValidCardsAndTimingHaveIndependentDenominators(){
        recommendation(turn,2,product,true);recommendation(turn,3,"SYNTHETIC_M8_UNKNOWN",false);
        jdbc.update("INSERT INTO product_feedback(turn_id,returned_product_id,suitable,updated_at) VALUES(?,?,TRUE,?),(?,'SYNTHETIC_M8_UNKNOWN',FALSE,?)",turn,product,at.plusYears(1),turn,at.plusYears(1));
        storedTurn(conversation,UUID.randomUUID().toString(),2,"COMPLETED",at,20L,null);
        storedTurn(conversation,UUID.randomUUID().toString(),3,"COMPLETED",at,null,"AI_REPORTED_ERROR");
        storedTurn(conversation,UUID.randomUUID().toString(),4,"UNKNOWN",at,0L,"AI_RESULT_UNKNOWN");
        storedTurn(conversation,UUID.randomUUID().toString(),5,"REJECTED",at,null,null);
        storedTurn(conversation,UUID.randomUUID().toString(),6,"PROCESSING",at,null,null);
        var s=statistics.read(admin,StatisticsRange.parse("2000-02-29","2000-02-29"));
        assertThat(s.chat().turns_received()).isEqualTo("6");assertThat(s.chat().turns_with_recommendations()).isEqualTo("1");
        assertThat(s.chat().recommendations_returned()).isEqualTo("3");assertThat(s.chat().valid_cards()).isEqualTo("2");assertThat(s.chat().error_turns()).isEqualTo("3");
        assertThat(s.feedback().total()).isEqualTo("2");assertThat(s.feedback().suitable_ratio()).isEqualTo("0.500000");
        assertThat(s.timing().completed()).isEqualTo(new StatisticsService.Latency("2","1","15.000","15","20"));
        assertThat(s.timing().failed()).isEqualTo(new StatisticsService.Latency("1","1","0.000","0","0"));
        assertThat(s.trace_coverage().test_case_missing()).isEqualTo("6");
        jdbc.update("UPDATE product_feedback SET suitable=FALSE WHERE turn_id=?",turn);
        assertThat(statistics.read(admin,StatisticsRange.parse("2000-02-29","2000-02-29")).feedback().suitable_ratio()).isEqualTo("0.000000");
    }
    @Test void utcBoundaryPagingEmptyNaAndStrictAdminFiltersAreChecked()throws Exception{
        storedTurn(conversation,UUID.randomUUID().toString(),2,"COMPLETED",at.toLocalDate().plusDays(1).atStartOfDay(),999L,null);
        var range=StatisticsRange.parse("2000-02-29","2000-02-29");
        assertThat(statistics.read(admin,range).chat().turns_received()).isEqualTo("1");
        assertThat(reads.list(own(),conversationId,0,1).next_after_turn_no()).isEqualTo("1");
        assertThat(reads.list(own(),conversationId,1,1).items()).extracting(ChatReadService.Turn::turn_no).containsExactly("2");
        var empty=statistics.read(admin,StatisticsRange.parse("1999-02-28","1999-02-28"));
        assertThat(empty.feedback().suitable_ratio()).isNull();assertThat(empty.timing().completed().mean_ms()).isNull();
        for(String query:List.of("from=2000-02-30&to=2000-02-30","from=2000-02-29&to=2000-02-28","from=1999-01-01&to=2000-02-29","from=2000-02-29&from=2000-03-01&to=2000-03-01","from=2000-02-29&to=2000-02-29&owner=1"))
            mvc.perform(get("/api/admin/statistics?"+query).with(user(admin))).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/admin/statistics?from=2000-02-29&to=2000-02-29").with(user(member))).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/statistics?from=2000-02-29&to=2000-02-29")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/statistics?from=2000-02-29&to=2000-02-29").with(user(admin))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Synthetic M8 input"))));
    }
}
