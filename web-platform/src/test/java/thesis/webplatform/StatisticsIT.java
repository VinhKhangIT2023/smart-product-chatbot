package thesis.webplatform;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import thesis.webplatform.account.*;
import thesis.webplatform.checkout.CheckoutService;
import thesis.webplatform.payment.*;
import thesis.webplatform.statistics.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Hand-calculated synthetic cohorts in guarded test DB; no real user content or provider. */
@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class StatisticsIT extends CheckoutFixture {
    @Autowired StatisticsService statistics;
    @Autowired PaymentTransitions payments;
    @Autowired MockMvc mvc;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwords;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean org.springframework.jdbc.core.JdbcTemplate observedJdbc;
    final List<Long> conversationIds=new ArrayList<>();
    final LocalDateTime start=LocalDateTime.of(2000,2,29,0,0);
    final StatisticsRange range=StatisticsRange.parse("2000-02-29","2000-02-29");
    private long conversation(AccountPrincipal a,LocalDateTime at){
        String id=UUID.randomUUID().toString();jdbc.update("INSERT INTO conversations(public_id,account_id,state,created_at,updated_at) VALUES(?,?,'ACTIVE',?,?)",id,a.id(),at,at);
        long key=number("SELECT id FROM conversations WHERE public_id=?",id);conversationIds.add(key);return key;
    }
    private long turn(long c,int no,String state,LocalDateTime at,Long duration,String error){
        boolean completed=state.equals("COMPLETED"),processing=state.equals("PROCESSING");String client=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,reply_safe,status,worker_claim_id,lease_until,binding_revision,requested_generation_id,returned_generation_id,allowed_pricing_modes,returned_ai_session_id,action,slots_json,context_changed,source_error_marker,error_code,received_at,completed_at,duration_ms) VALUES(?,?,?,?,?,?,?,?,?,?,0,?,?,JSON_ARRAY('FIXED_VND'),?,?,?,?,?,?,?,?,?)",
            c,client,no,UUID.randomUUID().toString(),"Synthetic private input never exported","a".repeat(64),completed?"Synthetic private reply never exported":null,state,processing?UUID.randomUUID().toString():null,processing?at.plusMinutes(2):null,generation,completed?generation:null,completed?"synthetic-binding":null,completed?"SEARCH_PRODUCTS":null,completed?"{\"brand\":\"Synthetic private slots\"}":null,completed?false:null,completed?error!=null:null,error,at,processing?null:at.plusSeconds(1),duration);
        return number("SELECT id FROM chat_turns WHERE conversation_id=? AND client_turn_id=?",c,client);
    }
    private void recommendation(long t,int rank,String product,boolean valid){
        jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,returned_payload_safe,card_snapshot_json,match_type,validation_state) VALUES(?,?,?,JSON_OBJECT(),?,'exact',?)",t,rank,product,valid?"{\"title\":\"Synthetic private card\"}":null,valid?"VALID":"UNKNOWN_ID");
    }
    private StatisticsService.Snapshot read(){return statistics.read(admin,range);}
    @AfterEach void chatCleanup(){
        for(long c:conversationIds){jdbc.update("UPDATE conversations SET processing_turn_id=NULL WHERE id=?",c);jdbc.update("DELETE f FROM product_feedback f JOIN chat_turns t ON t.id=f.turn_id WHERE t.conversation_id=?",c);jdbc.update("DELETE r FROM turn_recommendations r JOIN chat_turns t ON t.id=r.turn_id WHERE t.conversation_id=?",c);jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);}
    }
    @Test void emptyCohortHasZeroCountsAndMissingMetrics(){
        var s=read();assertThat(s.chat().turns_received()).isEqualTo("0");assertThat(s.chat().conversations_created()).isEqualTo("0");assertThat(s.feedback().suitable_ratio()).isNull();assertThat(s.timing().completed().mean_ms()).isNull();assertThat(s.timing().failed().median_ms()).isNull();assertThat(s.orders().confirmed().amount_vnd()).isEqualTo("0");
    }
    @Test void utcBoundariesConversationAndTurnCohortsAreDistinct(){
        long before=conversation(owner,start.minusDays(1)),inside=conversation(other,start),end=conversation(admin,start.plusDays(1));
        turn(before,1,"COMPLETED",start,0L,null);turn(inside,1,"COMPLETED",start.plusDays(1).minusNanos(1000),20L,null);turn(end,1,"COMPLETED",start.plusDays(1),999L,null);turn(before,2,"COMPLETED",start.minusNanos(1000),999L,null);
        var s=read();assertThat(s.chat().conversations_created()).isEqualTo("1");assertThat(s.chat().turns_received()).isEqualTo("2");assertThat(s.timing().completed().mean_ms()).isEqualTo("10.000");assertThat(s.timing().completed().median_ms()).isEqualTo("10");assertThat(s.timing().completed().p95_ms()).isEqualTo("20");
    }
    @Test void feedbackDenominatorUsesUniqueCurrentChoicesNotRanksOrOldUpdates(){
        long c=conversation(owner,start),t=turn(c,1,"COMPLETED",start,1L,null);recommendation(t,1,"SYNTHETIC_A",true);recommendation(t,2,"SYNTHETIC_A",true);recommendation(t,3,"UNKNOWN_B",false);
        jdbc.update("INSERT INTO product_feedback(turn_id,returned_product_id,suitable,updated_at) VALUES(?,'SYNTHETIC_A',TRUE,?),(?,'UNKNOWN_B',FALSE,?)",t,start.plusYears(1),t,start.plusYears(1));
        var s=read();assertThat(s.chat().turns_with_recommendations()).isEqualTo("1");assertThat(s.chat().recommendations_returned()).isEqualTo("3");assertThat(s.chat().valid_cards()).isEqualTo("2");assertThat(s.feedback().total()).isEqualTo("2");assertThat(s.feedback().suitable_ratio()).isEqualTo("0.500000");
        jdbc.update("UPDATE product_feedback SET suitable=FALSE WHERE turn_id=? AND returned_product_id='SYNTHETIC_A'",t);assertThat(read().feedback().suitable_ratio()).isEqualTo("0.000000");assertThat(read().feedback().total()).isEqualTo("2");
    }
    @Test void observedFailuresMissingRecoveryAndZeroLatencyAreKept(){
        long c=conversation(owner,start);for(int i=0;i<4;i++)turn(c,i+1,"COMPLETED",start,(long)i*10,null);
        turn(c,5,"COMPLETED",start,null,"AI_REPORTED_ERROR");turn(c,6,"UNKNOWN",start,120000L,"AI_RESULT_UNKNOWN");turn(c,7,"UNKNOWN",start,null,"AI_RESULT_UNKNOWN");turn(c,8,"REJECTED",start,null,null);turn(c,9,"PROCESSING",start,null,null);
        var s=read();assertThat(s.chat().error_turns()).isEqualTo("4");assertThat(s.chat().states()).containsEntry("PROCESSING","1").containsEntry("COMPLETED","5").containsEntry("UNKNOWN","2");
        assertThat(s.timing().completed()).isEqualTo(new StatisticsService.Latency("4","1","15.000","15","30"));assertThat(s.timing().failed()).isEqualTo(new StatisticsService.Latency("1","2","120000.000","120000","120000"));
        assertThat(s.timing().scope()).isEqualTo("AI_HTTP_AND_DECODE_MONOTONIC_MS");
    }
    @Test void latencyDoesNotLoseLongPrecisionAndP95UsesNearestRank(){
        long c=conversation(owner,start);turn(c,1,"COMPLETED",start,Long.MAX_VALUE,null);turn(c,2,"COMPLETED",start,Long.MAX_VALUE,null);
        var s=read();assertThat(s.timing().completed().median_ms()).isEqualTo(Long.toString(Long.MAX_VALUE));assertThat(s.timing().completed().mean_ms()).isEqualTo(Long.MAX_VALUE+".000");assertThat(s.timing().completed().p95_ms()).isEqualTo(Long.toString(Long.MAX_VALUE));
    }
    @Test void storedTraceMilestonesPreserveRanksVersionsSlotsAndUnknownMetadata(){
        long c=conversation(owner,start);for(int i=1;i<=5;i++){long t=turn(c,i,"COMPLETED",start.plusSeconds(i),10L*i,null);recommendation(t,1,"UNKNOWN_TRACE_"+i,false);}
        var rows=jdbc.queryForList("SELECT turn_no,requested_generation_id,returned_generation_id,mode,config_reference,test_case_id,hard_constraints_json,slots_json FROM chat_turns WHERE conversation_id=? AND turn_no IN (1,3,5) ORDER BY turn_no",c);
        assertThat(rows).hasSize(3);for(var row:rows){assertThat(((Number)row.get("requested_generation_id")).longValue()).isEqualTo(generation);assertThat(row.get("mode")).isEqualTo("UNKNOWN");assertThat(row.get("config_reference")).isNull();assertThat(row.get("test_case_id")).isNull();assertThat(row.get("hard_constraints_json")).isNull();assertThat(json.readTree(row.get("slots_json").toString()).path("brand").asString()).isEqualTo("Synthetic private slots");}
        assertThat(read().chat().recommendations_returned()).isEqualTo("5");assertThat(read().chat().valid_cards()).isEqualTo("0");assertThat(read().trace_coverage().config_missing()).isEqualTo("5");
        assertThat(number("SELECT COUNT(*) FROM turn_recommendations r JOIN chat_turns t ON t.id=r.turn_id WHERE t.conversation_id=? AND r.returned_rank=1",c)).isEqualTo(5);
    }
    @Test void aggregateUsesOneSnapshotWhileFeedbackIsChangedByAnotherTransaction(){
        long c=conversation(owner,start),t=turn(c,1,"COMPLETED",start,1L,null);recommendation(t,1,"SYNTHETIC_SNAPSHOT",true);
        jdbc.update("INSERT INTO product_feedback(turn_id,returned_product_id,suitable,updated_at) VALUES(?,'SYNTHETIC_SNAPSHOT',TRUE,?)",t,start);
        var changed=new java.util.concurrent.atomic.AtomicBoolean();var writer=new org.springframework.transaction.support.TransactionTemplate(transactions);writer.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        org.mockito.Mockito.doAnswer(call->{Object result=call.callRealMethod();if(changed.compareAndSet(false,true))writer.execute(status->{jdbc.update("UPDATE product_feedback SET suitable=FALSE WHERE turn_id=?",t);return null;});return result;})
            .when(observedJdbc).queryForObject(org.mockito.ArgumentMatchers.eq("SELECT COUNT(*) FROM conversations WHERE created_at>=? AND created_at<?"),org.mockito.ArgumentMatchers.eq(Long.class),org.mockito.ArgumentMatchers.any(Object[].class));
        assertThat(read().feedback().suitable_ratio()).isEqualTo("1.000000");assertThat(changed).isTrue();assertThat(read().feedback().suitable_ratio()).isEqualTo("0.000000");
    }
    private CheckoutService.OrderView held(){add(owner,product,1);return checkout.checkout(owner,input(quote(owner)));}
    private void paid(CheckoutService.OrderView order){var notification=new VnpayProtocol.Notification(order.order_id().replace("-",""),new BigDecimal(order.amount_vnd()).multiply(new BigDecimal("100")).toPlainString(),"00","00","123456789",null);assertThat(payments.applyVerified(notification,PaymentTransitions.Source.IPN)).isEqualTo(PaymentTransitions.Ack.APPLIED);}
    @Test void sandboxPaidWindowSeparatesExceptionAndCreationCohort(){
        var ready=held();paid(ready);var exception=held();payments.cancel(owner.id(),exception.order_id());jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);paid(exception);
        for(var o:List.of(ready,exception))jdbc.update("UPDATE payment_attempts SET succeeded_at=? WHERE order_id=(SELECT id FROM orders WHERE public_id=?)",start,o.order_id());
        var s=read();assertThat(s.orders().orders_created()).isEqualTo("0");assertThat(s.orders().ready()).isEqualTo(new StatisticsService.Paid("1","25000"));assertThat(s.orders().exceptions()).isEqualTo(new StatisticsService.Paid("1","25000"));assertThat(s.orders().confirmed()).isEqualTo(new StatisticsService.Paid("2","50000"));
        jdbc.update("UPDATE payment_attempts SET succeeded_at=? WHERE order_id=(SELECT id FROM orders WHERE public_id=?)",start.plusDays(1),ready.order_id());assertThat(read().orders().confirmed()).isEqualTo(new StatisticsService.Paid("1","25000"));
    }
    @Test void readingStatisticsNeverExpiresPendingOrReleasesStock(){
        var o=held();jdbc.update("UPDATE orders SET created_at=?,expires_at=? WHERE public_id=?",start,start.plusMinutes(15),o.order_id());
        long before=reserved(),events=number("SELECT COUNT(*) FROM payment_events");var s=read();assertThat(s.orders().current_states()).containsEntry("PENDING","1");assertThat(reserved()).isEqualTo(before);assertThat(number("SELECT COUNT(*) FROM payment_events")).isEqualTo(events);assertThat(number("SELECT COUNT(*) FROM orders WHERE public_id=? AND payment_state='PENDING'",o.order_id())).isEqualTo(1);
    }
    @Test void apiFiltersPrivilegesCurrentAccountAndPrivateData()throws Exception{
        long c=conversation(owner,start),t=turn(c,1,"COMPLETED",start,1L,null);recommendation(t,1,"SYNTHETIC_SECRET_ID",true);
        String endpoint="/api/admin/statistics?from=2000-02-29&to=2000-02-29";
        mvc.perform(get(endpoint)).andExpect(status().isUnauthorized());mvc.perform(get(endpoint).with(user(owner))).andExpect(status().isForbidden());
        var response=mvc.perform(get(endpoint).with(user(admin))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andExpect(header().string("Referrer-Policy","no-referrer")).andExpect(jsonPath("$.request_id").isString()).andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("Synthetic private","SYNTHETIC_SECRET_ID",owner.getUsername(),admin.getUsername(),"recipient_","account_id","input_message","slots_json","ai_session_id","precision","relevance_score");
        for(String bad:List.of("","?from=2000-02-29","?from=2000-02-29&to=2000-02-30","?from=2000-02-29&to=2000-02-29&extra=1","?from=2000-02-29&from=2000-02-29&to=2000-02-29","?from=2000-03-01&to=2000-02-29"))mvc.perform(get("/api/admin/statistics"+bad).with(user(admin))).andExpect(status().isUnprocessableEntity());
        mvc.perform(post(endpoint).with(user(admin))).andExpect(status().isForbidden());mvc.perform(post(endpoint).with(user(admin)).with(csrf().asHeader())).andExpect(status().isForbidden());
        jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",admin.id());assertThatThrownBy(()->read()).isInstanceOfSatisfying(StatisticsRequestException.class,e->assertThat(e.status()).isEqualTo(401));
    }
    @Test void forcedPasswordChangeAndRoleAreCheckedInsideService(){
        assertThatThrownBy(()->statistics.read(owner,range)).isInstanceOfSatisfying(StatisticsRequestException.class,e->assertThat(e.status()).isEqualTo(403));
        jdbc.update("UPDATE accounts SET must_change_password=TRUE WHERE id=?",admin.id());var current=new AccountPrincipal(accounts.findById(admin.id()).orElseThrow());assertThatThrownBy(()->statistics.read(current,range)).isInstanceOfSatisfying(StatisticsRequestException.class,e->assertThat(e.code()).isEqualTo("PASSWORD_CHANGE_REQUIRED"));
    }
    @Test void renderedPageUsesUtcAndDoesNotExposeRawTrace()throws Exception{
        mvc.perform(get("/admin/statistics").with(user(admin))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));mvc.perform(get("/admin/statistics").with(user(owner))).andExpect(status().isForbidden());mvc.perform(get("/js/statistics.js").with(user(owner))).andExpect(status().isForbidden());
        var html=mvc.perform(get("/admin/statistics").with(user(admin))).andReturn().getResponse().getContentAsString();assertThat(html).contains("Thống kê tư vấn","(UTC)","/js/statistics.js").doesNotContain("th:src=",owner.getUsername());
    }
    @Test void aggregateAndRenderedAdminSurviveTwoActualJarProcesses()throws Exception{
        long c=conversation(owner,start);turn(c,1,"COMPLETED",start,25L,null);
        String password="Synthetic-stats-password-8";jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",passwords.encode(password),admin.id());
        var rounds=List.of(StatisticsProcessProbe.run(json,admin.getUsername(),password,1),StatisticsProcessProbe.run(json,admin.getUsername(),password,2));
        var jar=java.nio.file.Path.of("target/web-platform-0.0.1-SNAPSHOT.jar");var hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(jar)));
        var proof=Map.of("time_utc",Instant.now().toString(),"jar_sha256",hash,"layer","REAL packaged ADMIN HTTP/MySQL test; synthetic cohort across two processes; no provider","rounds",rounds,"result","PASS");
        java.nio.file.Files.writeString(java.nio.file.Path.of("docs/verification/evidence/2026-10-09-W18/process-statistics-"+UUID.randomUUID()+".json"),json.writeValueAsString(proof),java.nio.file.StandardOpenOption.CREATE_NEW);
    }
}
