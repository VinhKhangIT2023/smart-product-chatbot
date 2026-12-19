package thesis.webplatform;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.*;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.chat.*;
import thesis.webplatform.chat.ai.AiChatClient;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** Committed, independently owned test fixtures and loopback STUB; never starts the real AI source. */
@SpringBootTest
@ActiveProfiles("db-test")
class ChatCoordinatorIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired ConversationService conversations;
    @Autowired ChatTurnService turns;
    @Autowired ChatCompletionService completion;
    @Autowired CatalogReadService catalog;
    @Autowired ObjectMapper json;
    ChatOwner owner;
    long generation;
    String version;
    Map<String,Object> previousPublication;
    HttpServer stub;
    ExecutorService handlers;
    ChatCoordinator coordinator;
    final AtomicInteger calls=new AtomicInteger();
    final Queue<JsonNode> requests=new ConcurrentLinkedQueue<>();
    final CountDownLatch release=new CountDownLatch(1);
    volatile boolean hold;
    volatile int status=200;
    volatile boolean mismatch;
    @BeforeEach void fixture() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        previousPublication=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        var now=LocalDateTime.now(ZoneOffset.UTC);String email="w12-worker-"+UUID.randomUUID()+"@example.invalid";
        var account=Account.register(email,email,"Synthetic worker owner","not-used-for-login",now);account.verifyEmail(now);account=accounts.saveAndFlush(account);owner=new ChatOwner(new AccountPrincipal(account),null);
        version=UUID.randomUUID().toString();jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),0,'W12_FIXTURE',UTC_TIMESTAMP(6))",version,"b".repeat(64));
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,version);
        jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
        stub=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);handlers=Executors.newFixedThreadPool(2);stub.setExecutor(handlers);
        stub.createContext("/chat",exchange->{
            try {
                assertThat(exchange.getRequestMethod()).isEqualTo("POST");assertThat(exchange.getRequestHeaders().getFirst("X-Chat-Test")).isEqualTo("synthetic-only");
                requests.add(json.readTree(exchange.getRequestBody().readAllBytes()));int sequence=calls.incrementAndGet();
                if(hold&&!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("Stub response release timed out.");
                var response=json.createObjectNode().put("session_id","stub-context-"+sequence).put("reply","Synthetic STUB reply").put("action","ASK_SOFT_SLOT").put("catalog_version",mismatch?UUID.randomUUID().toString():version).putNull("fx_snapshot_id");
                response.putObject("slots").putNull("brand");response.putArray("recommended_products");
                byte[] body=json.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(status,body.length);exchange.getResponseBody().write(body);
            } catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            finally {exchange.close();}
        });stub.start();
        coordinator=new ChatCoordinator(turns,completion,Optional.of(client()),Clock.systemUTC());
    }
    private AiChatClient client(){return new AiChatClient("http://127.0.0.1:"+stub.getAddress().getPort(),"X-Chat-Test","synthetic-only");}
    private ChatInput input(String text){return new ChatInput(UUID.randomUUID().toString(),text);}
    private String conversation(){return conversations.create(owner).conversation_id();}
    private void finished(String conversation,ChatInput input,String status){await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(turns.read(owner,conversation,input.clientTurnId()).status()).isEqualTo(status));}
    private void callCount(int count){await().atMost(Duration.ofSeconds(10)).untilAsserted(()->assertThat(calls.get()).isEqualTo(count));}
    private void code(Runnable action,String code){assertThatThrownBy(action::run).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo(code));}
    @Test void oneHttpDispatchAndCommittedResultAreReplayedAndNextTurnUsesReturnedBinding() {
        hold=true;String conversation=conversation();var input=input("Synthetic request");
        var admitted=coordinator.submit(owner,conversation,input);assertThat(admitted.status()).isEqualTo("PROCESSING");callCount(1);
        assertThat(coordinator.submit(owner,conversation,input)).isEqualTo(admitted);assertThat(calls.get()).isEqualTo(1);
        assertThat(requests.peek().properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("session_id","message","catalog_version","allowed_pricing_modes");
        assertThat(requests.peek().path("session_id").isNull()).isTrue();assertThat(requests.peek().path("allowed_pricing_modes").toString()).isEqualTo("[\"FIXED_VND\"]");
        release.countDown();finished(conversation,input,"COMPLETED");assertThat(coordinator.submit(owner,conversation,input).status()).isEqualTo("COMPLETED");assertThat(calls.get()).isEqualTo(1);
        var next=input("Synthetic follow up");coordinator.submit(owner,conversation,next);finished(conversation,next,"COMPLETED");callCount(2);
        var second=new ArrayList<>(requests).get(1);assertThat(second.path("session_id").asString()).isEqualTo("stub-context-1");
        long turn=jdbc.queryForObject("SELECT id FROM chat_turns WHERE client_turn_id=?",Long.class,next.clientTurnId());
        assertThat(jdbc.queryForObject("SELECT context_changed FROM chat_turns WHERE id=?",Boolean.class,turn)).isTrue();
        assertThat(jdbc.queryForObject("SELECT duration_ms FROM chat_turns WHERE id=?",Long.class,turn)).isGreaterThanOrEqualTo(0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE id=? AND ai_started_at IS NOT NULL AND ai_finished_at IS NOT NULL AND completed_at IS NOT NULL",Long.class,turn)).isEqualTo(1);
    }
    @Test void capacityRejectsBeforeCreatingAnotherTurnButStillAllowsAnOwnedReplay() {
        hold=true;String a=conversation(),b=conversation(),c=conversation();var first=input("Synthetic capacity one");var second=input("Synthetic capacity two");var third=input("Synthetic capacity three");
        var admitted=coordinator.submit(owner,a,first);coordinator.submit(owner,b,second);callCount(2);
        assertThat(coordinator.submit(owner,a,first)).isEqualTo(admitted);code(()->coordinator.submit(owner,c,third),"CHAT_CAPACITY");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE client_turn_id=?",Long.class,third.clientTurnId())).isZero();
        release.countDown();finished(a,first,"COMPLETED");finished(b,second,"COMPLETED");assertThat(calls.get()).isEqualTo(2);
    }
    @Test void rejectedAndWrongVersionResponsesBecomeUnknownWithoutRetryOrFabricatedResults() {
        status=503;String a=conversation();var first=input("Synthetic upstream failure");coordinator.submit(owner,a,first);finished(a,first,"UNKNOWN");callCount(1);
        assertThat(coordinator.submit(owner,a,first).status()).isEqualTo("UNKNOWN");assertThat(calls.get()).isEqualTo(1);
        code(()->coordinator.submit(owner,a,input("Synthetic require restart")),"CHAT_CONTEXT_LOST");
        status=200;mismatch=true;String b=conversations.restart(owner,a).conversation_id();var second=input("Synthetic wrong version");coordinator.submit(owner,b,second);finished(b,second,"UNKNOWN");callCount(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turn_recommendations WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id IN (SELECT id FROM conversations WHERE account_id=?))",Long.class,owner.account().id())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id IN (SELECT id FROM conversations WHERE account_id=?) AND reply_safe IS NULL AND duration_ms IS NOT NULL",Long.class,owner.account().id())).isEqualTo(2);
    }
    @Test void successfulLateResponseCannotCommitAfterExplicitRestart() throws Exception {
        coordinator.close();var checked=new CountDownLatch(1);
        var observing=new ChatCompletionService(jdbc,Clock.systemUTC(),catalog,json) {
            @Override public boolean complete(ChatTurnService.Claim claim,AiChatClient.Result result,LocalDateTime started,LocalDateTime finished,long duration) {
                try{return completion.complete(claim,result,started,finished,duration);}finally{checked.countDown();}
            }
        };
        coordinator=new ChatCoordinator(turns,observing,Optional.of(client()),Clock.systemUTC());hold=true;
        String old=conversation();var input=input("Synthetic late success");coordinator.submit(owner,old,input);callCount(1);
        var child=conversations.restart(owner,old);release.countDown();assertThat(checked.await(10,TimeUnit.SECONDS)).isTrue();
        assertThat(turns.read(owner,old,input.clientTurnId()).status()).isEqualTo("UNKNOWN");assertThat(conversations.read(owner,child.conversation_id()).state()).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=? AND ai_session_id IS NOT NULL",Long.class,owner.account().id())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE conversation_id IN (SELECT id FROM conversations WHERE account_id=?) AND reply_safe IS NOT NULL",Long.class,owner.account().id())).isZero();
    }
    @Test void disabledProviderAndUnavailablePublicationDoNotSendOrClaimNewTurns() {
        coordinator.close();coordinator=new ChatCoordinator(turns,completion,Optional.empty(),Clock.systemUTC());String conversation=conversation();var input=input("Synthetic disabled provider");
        code(()->coordinator.submit(owner,conversation,input),"AI_UNAVAILABLE");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE client_turn_id=?",Long.class,input.clientTurnId())).isZero();
        var accepted=turns.claim(owner,conversation,input);assertThat(coordinator.submit(owner,conversation,input)).isEqualTo(accepted.turn());
        coordinator.close();coordinator=new ChatCoordinator(turns,completion,Optional.of(client()),Clock.systemUTC());jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        assertThat(coordinator.submit(owner,conversation,input)).isEqualTo(accepted.turn());code(()->coordinator.submit(owner,conversation,input("Synthetic gated new turn")),"CATALOG_UNAVAILABLE");assertThat(calls.get()).isZero();
    }
    @AfterEach void removeOnlyOwnedFixturesAfterStoppingOurWorkers() throws Exception {
        release.countDown();if(coordinator!=null)coordinator.close();if(stub!=null)stub.stop(0);if(handlers!=null){handlers.shutdownNow();assertThat(handlers.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
        if(owner==null)return;long account=owner.account().id();
        jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",previousPublication.get("state"),previousPublication.get("active_generation_id"),previousPublication.get("switching_job_id"),previousPublication.get("revision"));
        var own=jdbc.queryForList("SELECT id FROM conversations WHERE account_id=?",Long.class,account);jdbc.update("UPDATE conversations SET state='CONTEXT_LOST',processing_turn_id=NULL,previous_conversation_id=NULL,replacement_conversation_id=NULL WHERE account_id=?",account);
        for(long c:own){jdbc.update("DELETE FROM turn_recommendations WHERE turn_id IN (SELECT id FROM chat_turns WHERE conversation_id=?)",c);jdbc.update("DELETE FROM chat_turns WHERE conversation_id=?",c);jdbc.update("DELETE FROM conversations WHERE id=?",c);}
        jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);accounts.deleteById(account);
    }
}
