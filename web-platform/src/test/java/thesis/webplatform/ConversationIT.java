package thesis.webplatform;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.account.*;
import thesis.webplatform.chat.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("db-test")
@Transactional
class ConversationIT {
    @Autowired ConversationService conversations;
    @Autowired AccountRepository accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired ChatTurnService turns;
    @Autowired PlatformTransactionManager transactions;
    final List<Long> accountIds=new ArrayList<>();
    final List<String> guestHashes=new ArrayList<>();
    final List<Long> fxIds=new ArrayList<>();
    Map<String,Object> previousPublication;
    ChatOwner member,other,admin,guest;
    long generation;
    @BeforeEach void fixture() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        previousPublication=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        member=member(false,false);other=member(false,false);admin=member(true,false);guest=guest();
        String publicId=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,product_count,schema_version,created_at) VALUES(?,'STAGED',0,'W12_FIXTURE',UTC_TIMESTAMP(6))",publicId);
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,publicId);
    }
    private ChatOwner member(boolean admin,boolean forced) {
        String address="w12-"+UUID.randomUUID()+"@example.invalid";var now=LocalDateTime.now(ZoneOffset.UTC);
        var account=forced?Account.adminCreated(address,address,"Synthetic chat owner","not-used-for-login",admin?Account.Role.ADMIN:Account.Role.MEMBER,now)
                :Account.register(address,address,"Synthetic chat owner","not-used-for-login",now);
        account.verifyEmail(now);
        if(admin&&!forced)account.changeAccess(Account.Role.ADMIN,false,now);
        account=accounts.saveAndFlush(account);accountIds.add(account.getId());
        return new ChatOwner(new AccountPrincipal(account),null);
    }
    private ChatOwner guest(){var owner=ChatOwner.from(null,new MockHttpServletRequest(),true);guestHashes.add(owner.guestHash());return owner;}
    private long id(String publicId){return jdbc.queryForObject("SELECT id FROM conversations WHERE public_id=?",Long.class,publicId);}
    private long turn(String conversation,long number,String client,String message){
        jdbc.update("INSERT INTO chat_turns(conversation_id,client_turn_id,turn_no,request_id,input_message,input_hash,status,worker_claim_id,lease_until,binding_revision,requested_generation_id,allowed_pricing_modes,received_at) VALUES(?,?,?,?,?,?,'PROCESSING',?,UTC_TIMESTAMP(6)+INTERVAL 120 SECOND,0,?,JSON_ARRAY('FIXED_VND'),UTC_TIMESTAMP(6))",id(conversation),client,number,UUID.randomUUID().toString(),message,"a".repeat(64),UUID.randomUUID().toString(),generation);
        return jdbc.queryForObject("SELECT id FROM chat_turns WHERE conversation_id=? AND client_turn_id=?",Long.class,id(conversation),client);
    }
    private void missing(Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(ChatRequestException.class,e->{assertThat(e.status()).isEqualTo(404);assertThat(e.code()).isEqualTo("CHAT_NOT_FOUND");});}
    private void checkViolation(Runnable action){
        assertThatThrownBy(action::run).isInstanceOfSatisfying(org.springframework.jdbc.UncategorizedSQLException.class,e->{
            assertThat(e.getSQLException().getErrorCode()).isEqualTo(3819);
            assertThat(e.getSQLException().getSQLState()).isEqualTo("HY000");
        });
    }
    private void publish() {
        jdbc.update("UPDATE catalog_generations SET state='ACTIVE',manifest_hash=?,proof_json=JSON_OBJECT('fixture_only',TRUE) WHERE id=?","b".repeat(64),generation);
        jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
    }
    private ChatInput message(String value){return new ChatInput(UUID.randomUUID().toString(),value);}
    private long fx(Instant updated) {
        String id=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) VALUES(?,'W12_FIXTURE','USD','VND',25000,?,?,?,'VALIDATED')",id,LocalDateTime.ofInstant(updated,ZoneOffset.UTC),LocalDateTime.ofInstant(updated,ZoneOffset.UTC),"c".repeat(64));
        long key=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,id);fxIds.add(key);jdbc.update("UPDATE catalog_generations SET fx_snapshot_id=? WHERE id=?",key,generation);return key;
    }
    @Test void claimDedupeIsExactAndSurvivesPublicationGateChangesWithoutAnotherClaim() {
        publish();var conversation=conversations.create(member);var input=message("  Synthetic message 🍚  ");
        var admission=turns.claim(member,conversation.conversation_id(),input);assertThat(admission.claim()).isNotNull();assertThat(admission.turn().status()).isEqualTo("PROCESSING");
        assertThat(admission.claim().allowedModes()).containsExactly(thesis.webplatform.chat.ai.AiChatClient.PricingMode.FIXED_VND);
        assertThat(admission.claim().fxPublicId()).isNull();assertThat(admission.claim().aiSessionId()).isNull();
        assertThat(admission.claim().toString()).doesNotContain(input.message(),admission.claim().workerClaimId());
        jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        var duplicate=turns.claim(member,conversation.conversation_id(),new ChatInput(input.clientTurnId(),"Synthetic message 🍚"));
        assertThat(duplicate.claim()).isNull();assertThat(duplicate.turn()).isEqualTo(admission.turn());
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),new ChatInput(input.clientTurnId(),"synthetic message 🍚"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("TURN_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,id(conversation.conversation_id()))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT next_turn_no FROM conversations WHERE public_id=?",Long.class,conversation.conversation_id())).isEqualTo(2);
    }
    @Test void gateBusyOwnerAndStalePrincipalCannotCreateAnotherTurn() {
        var conversation=conversations.create(member);var input=message("Synthetic");
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),input)).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CATALOG_UNAVAILABLE"));
        publish();var accepted=turns.claim(member,conversation.conversation_id(),input);
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),message("Next"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_BUSY"));
        missing(()->turns.read(admin,conversation.conversation_id(),input.clientTurnId()));missing(()->turns.claim(guest,conversation.conversation_id(),input));missing(()->turns.read(other,conversation.conversation_id(),input.clientTurnId()));
        jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",member.account().id());
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),input)).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(401));
        assertThat(accepted.claim()).isNotNull();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,id(conversation.conversation_id()))).isEqualTo(1);
    }
    @Test void switchingBlocksNewAdmissionButAllowsAnOwnedReplayAndPoll() {
        publish();var conversation=conversations.create(guest);var input=message("Synthetic switching");var admitted=turns.claim(guest,conversation.conversation_id(),input);
        String job=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,created_at,updated_at) VALUES(?,?,'SWITCHING',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",job,generation);
        long jobId=jdbc.queryForObject("SELECT id FROM catalog_sync_jobs WHERE public_id=?",Long.class,job);
        jdbc.update("UPDATE publication_control SET state='SWITCHING',switching_job_id=? WHERE id=1",jobId);
        assertThat(turns.read(guest,conversation.conversation_id(),input.clientTurnId())).isEqualTo(admitted.turn());
        assertThat(turns.claim(guest,conversation.conversation_id(),input).claim()).isNull();
        assertThatThrownBy(()->turns.claim(guest,conversation.conversation_id(),message("New turn"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CATALOG_UNAVAILABLE"));
    }
    @Test void leaseBoundaryRecoveryIsDurableAndNeverCreatesAReplacementPost() {
        publish();var now=Instant.parse("2026-10-09T00:00:00Z");var claimant=new ChatTurnService(jdbc,Clock.fixed(now,ZoneOffset.UTC));
        var conversation=conversations.create(member);var input=message("Synthetic lease");var claim=claimant.claim(member,conversation.conversation_id(),input).claim();
        var early=new ChatTurnService(jdbc,Clock.fixed(now.plusSeconds(119),ZoneOffset.UTC));assertThat(early.recoverExpired(claim.conversationId())).isFalse();
        var expired=new ChatTurnService(jdbc,Clock.fixed(now.plusSeconds(120),ZoneOffset.UTC));assertThat(expired.expiredCandidates(10)).containsExactly(claim.conversationId());
        assertThat(expired.recoverExpired(claim.conversationId())).isTrue();assertThat(expired.recoverExpired(claim.conversationId())).isFalse();
        assertThat(turns.read(member,conversation.conversation_id(),input.clientTurnId()).status()).isEqualTo("UNKNOWN");
        assertThat(turns.claim(member,conversation.conversation_id(),input).claim()).isNull();
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),message("Do not retry AI"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_CONTEXT_LOST"));
        assertThat(conversations.read(member,conversation.conversation_id()).state()).isEqualTo("CONTEXT_LOST");assertThat(turns.markUnknown(claim)).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,claim.conversationId())).isEqualTo(1);
    }
    @Test void staleClaimAfterExplicitRestartCannotChangeReplacementOrTheOriginalAgain() {
        publish();var conversation=conversations.create(member);var input=message("Synthetic late worker");var claim=turns.claim(member,conversation.conversation_id(),input).claim();
        var replacement=conversations.restart(member,conversation.conversation_id());assertThat(turns.markUnknown(claim)).isFalse();
        assertThat(turns.read(member,conversation.conversation_id(),input.clientTurnId()).status()).isEqualTo("UNKNOWN");
        assertThat(conversations.read(member,replacement.conversation_id()).state()).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT binding_revision FROM conversations WHERE public_id=?",Long.class,conversation.conversation_id())).isEqualTo(1);
    }
    @Test void unknownTransitionIsSingleUseAndReplayStillWorksThroughErrorGate() {
        publish();var conversation=conversations.create(member);var input=message("Synthetic uncertain outcome");var claim=turns.claim(member,conversation.conversation_id(),input).claim();
        assertThat(turns.markUnknown(claim)).isTrue();assertThat(turns.markUnknown(claim)).isFalse();jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        var replay=turns.claim(member,conversation.conversation_id(),input);assertThat(replay.claim()).isNull();assertThat(replay.turn().status()).isEqualTo("UNKNOWN");assertThat(replay.turn().error_code()).isEqualTo("AI_RESULT_UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT binding_revision FROM conversations WHERE public_id=?",Long.class,conversation.conversation_id())).isEqualTo(1);
    }
    @Test void fxEligibilityUsesSourceAgeWhileExpectedIdRemainsTheGenerationSnapshot() {
        publish();Instant now=Instant.parse("2026-10-09T00:00:00Z");long fx=fx(now.minusSeconds(72*3600));
        var atBoundary=new ChatTurnService(jdbc,Clock.fixed(now,ZoneOffset.UTC));var first=conversations.create(member);var firstClaim=atBoundary.claim(member,first.conversation_id(),message("Synthetic 72h")).claim();
        assertThat(firstClaim.allowedModes()).contains(thesis.webplatform.chat.ai.AiChatClient.PricingMode.USD_DERIVED);assertThat(firstClaim.fxId()).isEqualTo(fx);
        var expired=new ChatTurnService(jdbc,Clock.fixed(now.plusNanos(1),ZoneOffset.UTC));var second=conversations.create(member);var secondClaim=expired.claim(member,second.conversation_id(),message("Synthetic expired")).claim();
        assertThat(secondClaim.allowedModes()).containsExactly(thesis.webplatform.chat.ai.AiChatClient.PricingMode.FIXED_VND);assertThat(secondClaim.fxPublicId()).isEqualTo(firstClaim.fxPublicId());
        var future=new ChatTurnService(jdbc,Clock.fixed(now.minusSeconds(73*3600),ZoneOffset.UTC));var third=conversations.create(member);
        assertThat(future.claim(member,third.conversation_id(),message("Synthetic future timestamp")).claim().allowedModes()).containsExactly(thesis.webplatform.chat.ai.AiChatClient.PricingMode.FIXED_VND);
    }
    @Test void generationMismatchAndCounterOverflowRejectBeforeInsertingAnyTurn() {
        publish();var conversation=conversations.create(member);jdbc.update("UPDATE conversations SET generation_id=?,next_turn_no=9223372036854775807 WHERE public_id=?",generation,conversation.conversation_id());
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),message("Synthetic overflow"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_VERSION_EXHAUSTED"));
        String otherGeneration=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_generations(public_id,state,product_count,schema_version,created_at) VALUES(?,'STAGED',0,'W12_FIXTURE',UTC_TIMESTAMP(6))",otherGeneration);
        long otherId=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,otherGeneration);jdbc.update("UPDATE conversations SET generation_id=?,next_turn_no=1 WHERE public_id=?",otherId,conversation.conversation_id());
        assertThatThrownBy(()->turns.claim(member,conversation.conversation_id(),message("Synthetic changed catalog"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_CONTEXT_CHANGED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,id(conversation.conversation_id()))).isZero();
    }
    @Test void claimLeaseMatchesThePersistedMicrosecondDeadline() {
        publish();var now=Instant.parse("2026-10-09T00:00:00.123456789Z");var claimant=new ChatTurnService(jdbc,Clock.fixed(now,ZoneOffset.UTC));
        var conversation=conversations.create(member);var claim=claimant.claim(member,conversation.conversation_id(),message("Synthetic precision boundary")).claim();
        var stored=jdbc.queryForObject("SELECT lease_until FROM chat_turns WHERE id=?",LocalDateTime.class,claim.turnId());
        assertThat(claim.leaseUntil()).isEqualTo(stored);
    }
    @Test void dispatchMarkerIsSingleUseAndObservedFailureKeepsOnlyActualTiming() {
        publish();var now=Instant.parse("2026-10-09T00:00:00.123456789Z");var worker=new ChatTurnService(jdbc,Clock.fixed(now,ZoneOffset.UTC));
        var conversation=conversations.create(member);var input=message("Synthetic one dispatch");var claim=worker.claim(member,conversation.conversation_id(),input).claim();
        assertThat(worker.findExisting(member,conversation.conversation_id(),input).status()).isEqualTo("PROCESSING");
        missing(()->worker.findExisting(other,conversation.conversation_id(),input));
        assertThatThrownBy(()->worker.findExisting(member,conversation.conversation_id(),new ChatInput(input.clientTurnId(),"Different"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("TURN_CONFLICT"));
        var started=worker.beginCall(claim);assertThat(started).isEqualTo(jdbc.queryForObject("SELECT ai_started_at FROM chat_turns WHERE id=?",LocalDateTime.class,claim.turnId()));
        assertThat(started).isNotNull();assertThat(worker.beginCall(claim)).isNull();
        assertThat(worker.read(member,conversation.conversation_id(),input.clientTurnId()).status()).isEqualTo("PROCESSING");
        var finish=started.plusSeconds(2);assertThat(worker.markUnknownObserved(claim,finish,2034)).isTrue();assertThat(worker.markUnknownObserved(claim,finish,9999)).isFalse();
        assertThat(jdbc.queryForObject("SELECT duration_ms FROM chat_turns WHERE id=?",Long.class,claim.turnId())).isEqualTo(2034);
        assertThat(jdbc.queryForObject("SELECT ai_finished_at FROM chat_turns WHERE id=?",LocalDateTime.class,claim.turnId())).isEqualTo(finish);
        assertThat(worker.beginCall(claim)).isNull();assertThat(worker.findExisting(member,conversation.conversation_id(),input).status()).isEqualTo("UNKNOWN");
    }
    @Test void dispatchAfterExpiryOrRestartDoesNotStartHttpOrInventTiming() {
        publish();Instant now=Instant.parse("2026-10-09T00:00:00Z");var claimant=new ChatTurnService(jdbc,Clock.fixed(now,ZoneOffset.UTC));
        var conversation=conversations.create(member);var input=message("Synthetic expired queue");var claim=claimant.claim(member,conversation.conversation_id(),input).claim();
        var late=new ChatTurnService(jdbc,Clock.fixed(now.plusSeconds(120),ZoneOffset.UTC));assertThat(late.beginCall(claim)).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,claim.turnId())).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT ai_started_at FROM chat_turns WHERE id=?",LocalDateTime.class,claim.turnId())).isNull();
        assertThat(jdbc.queryForObject("SELECT duration_ms FROM chat_turns WHERE id=?",Long.class,claim.turnId())).isNull();
        var next=conversations.restart(member,conversation.conversation_id());var queued=claimant.claim(member,next.conversation_id(),message("Synthetic queued restart")).claim();
        var replacement=conversations.restart(member,next.conversation_id());assertThat(claimant.beginCall(queued)).isNull();
        assertThat(conversations.read(member,replacement.conversation_id()).state()).isEqualTo("ACTIVE");
        assertThat(claimant.markUnknownObserved(queued,LocalDateTime.ofInstant(now,ZoneOffset.UTC),1)).isFalse();
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentDispatchersCommitOneStartMarker() throws Exception {
        publish();var conversation=conversations.create(member);var claim=turns.claim(member,conversation.conversation_id(),message("Synthetic simultaneous dispatch")).claim();
        var pool=Executors.newFixedThreadPool(2);var barrier=new CyclicBarrier(2);
        try {
            var a=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return turns.beginCall(claim);});
            var b=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return turns.beginCall(claim);});
            var first=a.get(30,TimeUnit.SECONDS);var second=b.get(30,TimeUnit.SECONDS);
            assertThat((first!=null?1:0)+(second!=null?1:0)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT ai_started_at FROM chat_turns WHERE id=?",LocalDateTime.class,claim.turnId())).isEqualTo(first!=null?first:second);
            assertThat(turns.read(member,conversation.conversation_id(),claim.clientTurnId()).status()).isEqualTo("PROCESSING");
        } finally {pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    @Test void ownerPredicatesRejectOtherMembersAdminsGuestsAndMalformedIds() {
        var conversation=conversations.create(member);assertThat(conversations.read(member,conversation.conversation_id())).isEqualTo(conversation);
        missing(()->conversations.read(other,conversation.conversation_id()));missing(()->conversations.read(admin,conversation.conversation_id()));
        missing(()->conversations.read(guest,conversation.conversation_id()));missing(()->conversations.restart(other,conversation.conversation_id()));
        for(String value:List.of("bad",UUID.randomUUID().toString(),conversation.conversation_id().toUpperCase(Locale.ROOT)))missing(()->conversations.read(member,value));
        assertThat(conversation.generation_id()).isNull();assertThat(conversation.state()).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class)).isNull();
    }
    @Test void guestReadRequiresTheSameCurrentSessionAndLoginDoesNotTransferOwnership() {
        var conversation=conversations.create(guest);missing(()->conversations.read(guest(),conversation.conversation_id()));
        missing(()->conversations.read(member,conversation.conversation_id()));missing(()->conversations.read(admin,conversation.conversation_id()));
        assertThat(conversations.read(guest,conversation.conversation_id()).conversation_id()).isEqualTo(conversation.conversation_id());
        jdbc.update("UPDATE conversations SET ai_session_id='opaque-private-ai-binding' WHERE public_id=?",conversation.conversation_id());
        assertThat(conversations.read(guest,conversation.conversation_id()).toString()).doesNotContain("opaque-private-ai-binding",guest.guestHash());
    }
    @Test void memberRestartPreservesHistoryAndIsIdempotentWithoutCopyingAiContext() {
        var original=conversations.create(member);jdbc.update("UPDATE conversations SET ai_session_id='old-ai-context',generation_id=? WHERE public_id=?",generation,original.conversation_id());
        var replacement=conversations.restart(member,original.conversation_id());
        assertThat(replacement.previous_conversation_id()).isEqualTo(original.conversation_id());assertThat(replacement.generation_id()).isNull();
        assertThat(conversations.restart(member,original.conversation_id())).isEqualTo(replacement);
        var old=conversations.read(member,original.conversation_id());assertThat(old.state()).isEqualTo("REPLACED");assertThat(old.replacement_conversation_id()).isEqualTo(replacement.conversation_id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,member.account().id())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT ai_session_id FROM conversations WHERE public_id=?",String.class,replacement.conversation_id())).isNull();
        assertThat(jdbc.queryForObject("SELECT binding_revision FROM conversations WHERE public_id=?",Long.class,original.conversation_id())).isEqualTo(1);
    }
    @Test void guestRestartHasNoPersistentHistoryChainButReusesItsReplacementReceipt() {
        var original=conversations.create(guest);var replacement=conversations.restart(guest,original.conversation_id());
        assertThat(replacement.previous_conversation_id()).isNull();assertThat(conversations.restart(guest,original.conversation_id())).isEqualTo(replacement);
        missing(()->conversations.read(guest(),replacement.conversation_id()));
    }
    @Test void restartMakesAnOutstandingTurnUnknownAndChangesTheBindingFence() {
        var original=conversations.create(member);long turn=turn(original.conversation_id(),1,UUID.randomUUID().toString(),"Synthetic message");
        jdbc.update("UPDATE conversations SET processing_turn_id=? WHERE public_id=?",turn,original.conversation_id());
        var replacement=conversations.restart(member,original.conversation_id());
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,turn)).isEqualTo("UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT error_code FROM chat_turns WHERE id=?",String.class,turn)).isEqualTo("AI_RESULT_UNKNOWN");
        assertThat(jdbc.queryForObject("SELECT lease_until FROM chat_turns WHERE id=?",LocalDateTime.class,turn)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE public_id=? AND processing_turn_id IS NULL AND state='REPLACED' AND binding_revision=1 AND row_version=1",Long.class,original.conversation_id())).isEqualTo(1);
        assertThat(replacement.state()).isEqualTo("ACTIVE");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,id(original.conversation_id()))).isEqualTo(1);
    }
    @Test void currentDatabaseAccessStateIsCheckedEvenWithACachedPrincipal() {
        var original=conversations.create(member);
        for(String change:List.of("security_revision=security_revision+1","role='ADMIN'","locked=TRUE","email_verified_at=NULL","must_change_password=TRUE")) {
            jdbc.update("UPDATE accounts SET "+change+" WHERE id=?",member.account().id());
            assertThatThrownBy(()->conversations.read(member,original.conversation_id())).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(401));
            jdbc.update("UPDATE accounts SET security_revision=?,role='MEMBER',locked=FALSE,email_verified_at=UTC_TIMESTAMP(6),must_change_password=FALSE WHERE id=?",member.account().securityRevision(),member.account().id());
        }
        var forced=member(false,true);
        assertThatThrownBy(()->conversations.create(forced)).isInstanceOfSatisfying(ChatRequestException.class,e->{assertThat(e.status()).isEqualTo(403);assertThat(e.code()).isEqualTo("PASSWORD_CHANGE_REQUIRED");});
    }
    @Test void schemaEnforcesOneProcessingTurnAndSameConversationPointer() {
        var a=conversations.create(member);var b=conversations.create(member);String client=UUID.randomUUID().toString();long first=turn(a.conversation_id(),1,client,"Synthetic");
        assertThatThrownBy(()->turn(a.conversation_id(),2,UUID.randomUUID().toString(),"Synthetic")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE conversations SET processing_turn_id=? WHERE public_id=?",first,b.conversation_id())).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("UPDATE chat_turns SET status='UNKNOWN',lease_until=NULL,completed_at=UTC_TIMESTAMP(6) WHERE id=?",first);
        assertThatThrownBy(()->turn(a.conversation_id(),2,client,"Synthetic")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(turn(a.conversation_id(),2,UUID.randomUUID().toString(),"Synthetic")).isGreaterThan(first);
        checkViolation(()->jdbc.update("UPDATE conversations SET guest_session_hash=? WHERE public_id=?","a".repeat(64),a.conversation_id()));
    }
    @Test void unicodeTextBoundsAndMissingFxAreEnforcedWithoutTruncatingLongReplies() {
        var conversation=conversations.create(member);long t=turn(conversation.conversation_id(),1,UUID.randomUUID().toString(),"🍚".repeat(2000));
        checkViolation(()->jdbc.update("UPDATE chat_turns SET input_message=? WHERE id=?","🍚".repeat(2001),t));
        checkViolation(()->jdbc.update("UPDATE chat_turns SET allowed_pricing_modes=JSON_ARRAY('USD_DERIVED') WHERE id=?",t));
        checkViolation(()->jdbc.update("UPDATE chat_turns SET allowed_pricing_modes=JSON_ARRAY('INVENTED') WHERE id=?",t));
        checkViolation(()->jdbc.update("UPDATE chat_turns SET slots_json=JSON_ARRAY() WHERE id=?",t));
        String reply="🍚".repeat(20000);
        jdbc.update("UPDATE chat_turns SET status='COMPLETED',reply_safe=?,action='SEARCH_PRODUCTS',slots_json=JSON_OBJECT(),returned_ai_session_id='fixture-session',returned_generation_id=?,lease_until=NULL,completed_at=UTC_TIMESTAMP(6),duration_ms=0 WHERE id=?",reply,generation,t);
        assertThat(jdbc.queryForObject("SELECT reply_safe FROM chat_turns WHERE id=?",String.class,t)).isEqualTo(reply);
        checkViolation(()->jdbc.update("UPDATE chat_turns SET reply_safe=? WHERE id=?",reply+"🍚",t));
        checkViolation(()->jdbc.update("UPDATE chat_turns SET duration_ms=-1 WHERE id=?",t));
        jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,returned_payload_safe,validation_state) VALUES(?,1,'UNKNOWN_SOURCE_ID',JSON_OBJECT(),'UNKNOWN_ID')",t);
        assertThat(jdbc.queryForObject("SELECT product_id FROM turn_recommendations WHERE turn_id=?",Long.class,t)).isNull();
        assertThatThrownBy(()->jdbc.update("INSERT INTO turn_recommendations(turn_id,returned_rank,returned_product_id,returned_payload_safe,validation_state) VALUES(?,1,'OTHER',JSON_OBJECT(),'UNKNOWN_ID')",t)).isInstanceOf(DataIntegrityViolationException.class);
    }
    @Test void overflowAndInconsistentProcessingPointerCannotPartiallyCreateAReplacement() {
        var original=conversations.create(member);jdbc.update("UPDATE conversations SET row_version=9223372036854775807 WHERE public_id=?",original.conversation_id());
        assertThatThrownBy(()->conversations.restart(member,original.conversation_id())).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_VERSION_EXHAUSTED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,member.account().id())).isEqualTo(1);
        assertThat(conversations.read(member,original.conversation_id()).state()).isEqualTo("ACTIVE");
        jdbc.update("UPDATE conversations SET row_version=0 WHERE public_id=?",original.conversation_id());
        long t=turn(original.conversation_id(),1,UUID.randomUUID().toString(),"Synthetic");
        jdbc.update("UPDATE chat_turns SET status='UNKNOWN',lease_until=NULL,completed_at=UTC_TIMESTAMP(6) WHERE id=?",t);
        jdbc.update("UPDATE conversations SET processing_turn_id=? WHERE public_id=?",t,original.conversation_id());
        assertThatThrownBy(()->conversations.restart(member,original.conversation_id())).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_STATE_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,member.account().id())).isEqualTo(1);
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentSameTurnAdmissionsReturnOneDurableClaim() throws Exception {
        publish();var conversation=conversations.create(member);var input=message("Synthetic simultaneous replay");
        var pool=Executors.newFixedThreadPool(2);var barrier=new CyclicBarrier(2);
        try {
            var a=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return turns.claim(member,conversation.conversation_id(),input);});
            var b=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return turns.claim(member,conversation.conversation_id(),input);});
            var first=a.get(30,TimeUnit.SECONDS);var second=b.get(30,TimeUnit.SECONDS);
            assertThat(first.turn()).isEqualTo(second.turn());assertThat(List.of(first,second).stream().filter(r->r.claim()!=null).count()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,id(conversation.conversation_id()))).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT next_turn_no FROM conversations WHERE public_id=?",Long.class,conversation.conversation_id())).isEqualTo(2);
        } finally {pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void publicationLockIsRetainedUntilProcessingAdmissionCommits() throws Exception {
        publish();var conversation=conversations.create(member);var input=message("Synthetic publication boundary");
        var pool=Executors.newFixedThreadPool(2);var admitted=new CountDownLatch(1);var release=new CountDownLatch(1);var publisherStarted=new CountDownLatch(1);
        try {
            var a=pool.submit(()->new TransactionTemplate(transactions).execute(status->{
                var result=turns.claim(member,conversation.conversation_id(),input);admitted.countDown();
                try {if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("Test admission release timed out.");}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("Test interrupted.");}
                return result;
            }));
            assertThat(admitted.await(10,TimeUnit.SECONDS)).isTrue();
            var b=pool.submit(()->new TransactionTemplate(transactions).execute(status->{
                publisherStarted.countDown();jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);
                long existing=jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=? AND status='PROCESSING'",Long.class,id(conversation.conversation_id()));
                jdbc.update("UPDATE publication_control SET state='ERROR',revision=revision+1 WHERE id=1");return existing;
            }));
            assertThat(publisherStarted.await(10,TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(()->b.get(250,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();assertThat(a.get(30,TimeUnit.SECONDS).claim()).isNotNull();assertThat(b.get(30,TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(turns.claim(member,conversation.conversation_id(),input).claim()).isNull();
        } finally {release.countDown();pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void failureAfterTurnInsertRollsBackAdmissionAndConversationCounters() {
        publish();var conversation=conversations.create(member);var input=message("Synthetic atomic claim");
        var fault=new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql,Object...args) {
                if(sql.startsWith("UPDATE conversations SET generation_id="))throw new IllegalStateException("Injected failure after turn insert.");
                return super.update(sql,args);
            }
        };
        var failing=new ChatTurnService(fault,Clock.systemUTC());
        assertThatThrownBy(()->new TransactionTemplate(transactions).execute(status->failing.claim(member,conversation.conversation_id(),input))).isInstanceOf(IllegalStateException.class).hasMessage("Injected failure after turn insert.");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id=?",Long.class,id(conversation.conversation_id()))).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE public_id=? AND next_turn_no=1 AND row_version=0 AND processing_turn_id IS NULL AND generation_id IS NULL",Long.class,conversation.conversation_id())).isEqualTo(1);
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void replacementInsertFailureRollsBackOutstandingTurnInvalidation() {
        var original=conversations.create(member);long t=turn(original.conversation_id(),1,UUID.randomUUID().toString(),"Synthetic rollback fixture");
        jdbc.update("UPDATE conversations SET processing_turn_id=? WHERE public_id=?",t,original.conversation_id());
        // Occupy the unique parent link to force failure after the old turn's UPDATE, inside the service transaction.
        jdbc.update("INSERT INTO conversations(public_id,account_id,previous_conversation_id,state,created_at,updated_at) VALUES(?,?,?,'ACTIVE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",UUID.randomUUID().toString(),member.account().id(),id(original.conversation_id()));
        assertThatThrownBy(()->conversations.restart(member,original.conversation_id())).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_STATE_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT status FROM chat_turns WHERE id=?",String.class,t)).isEqualTo("PROCESSING");
        assertThat(jdbc.queryForObject("SELECT completed_at FROM chat_turns WHERE id=?",LocalDateTime.class,t)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE public_id=? AND state='ACTIVE' AND processing_turn_id=? AND binding_revision=0 AND row_version=0 AND replacement_conversation_id IS NULL",Long.class,original.conversation_id(),t)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,member.account().id())).isEqualTo(2);
    }
    @Test
    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void concurrentRestartsCommitExactlyOneReplacement() throws Exception {
        var original=conversations.create(member);var pool=Executors.newFixedThreadPool(2);var barrier=new CyclicBarrier(2);
        try {
            var a=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return conversations.restart(member,original.conversation_id());});
            var b=pool.submit(()->{barrier.await(10,TimeUnit.SECONDS);return conversations.restart(member,original.conversation_id());});
            assertThat(a.get(30,TimeUnit.SECONDS)).isEqualTo(b.get(30,TimeUnit.SECONDS));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,member.account().id())).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT row_version FROM conversations WHERE public_id=?",Long.class,original.conversation_id())).isEqualTo(1);
        } finally {pool.shutdownNow();assertThat(pool.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    }
    @AfterEach void removeOnlyOwnCommittedConcurrencyFixtures() {
        if(TransactionSynchronizationManager.isActualTransactionActive())return;
        jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",previousPublication.get("state"),previousPublication.get("active_generation_id"),previousPublication.get("switching_job_id"),previousPublication.get("revision"));
        for(long account:accountIds)removeConversations("account_id=?",account);
        for(String hash:guestHashes)removeConversations("guest_session_hash=?",hash);
        jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",generation);
        jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);
        for(long fx:fxIds)jdbc.update("DELETE FROM fx_snapshots WHERE id=?",fx);
        for(long account:accountIds)accounts.deleteById(account);
    }
    private void removeConversations(String predicate,Object owner){
        var own=jdbc.queryForList("SELECT id FROM conversations WHERE "+predicate,Long.class,owner);
        jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,previous_conversation_id=NULL,replacement_conversation_id=NULL WHERE "+predicate,owner);
        for(long c:own){jdbc.update("DELETE FROM turn_recommendations WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id=?)",c);jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);}
    }
}
