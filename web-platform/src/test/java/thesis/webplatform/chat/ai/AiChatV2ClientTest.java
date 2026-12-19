package thesis.webplatform.chat.ai;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.chat.*;
import static org.assertj.core.api.Assertions.*;

class AiChatV2ClientTest {
    JsonMapper json=JsonMapper.builder().build();HttpServer server;String base,sid=UUID.randomUUID().toString();JsonNode sample;
    List<JsonNode> posts=new CopyOnWriteArrayList<>();AtomicInteger bootstraps=new AtomicInteger(),turns=new AtomicInteger(),caps=new AtomicInteger();
    boolean blocked,malformed,changed;String outcome="SUCCESS";
    @BeforeEach void start()throws Exception{
        try(var stream=getClass().getResourceAsStream("/aiu05/closing-search-synthetic.json")){sample=json.readTree(stream.readAllBytes());}
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{
            String path=exchange.getRequestURI().getPath();JsonNode value;int status=200;
            if(path.equals("/chat/capabilities")){caps.incrementAndGet();value=capability();if(changed&&caps.get()>1)value.asObject().put("ai_revision",99);}
            else if(path.equals("/chat/admission"))value=json.createObjectNode().put("protocol_version",2).put("engine_epoch","fixture-engine").put("config_epoch",sample.path("trace").path("config_epoch").asString()).put("provider_mode",providerMode()).put("available",!blocked).put("code",blocked?"STANDING_BUDGET_EXHAUSTED":"READY");
            else {var body=json.readTree(exchange.getRequestBody().readAllBytes());posts.add(body);
                if(path.equals("/chat/sessions")){bootstraps.incrementAndGet();value=json.createObjectNode().put("protocol_version",2).put("outcome","SUCCESS").put("session_id",sid).put("context_changed",true);}
                else {turns.incrementAndGet();value=sample.deepCopy();value.asObject().put("session_id",sid).put("outcome",outcome);
                    if(!outcome.equals("SUCCESS")){value.asObject().put("action","RETRY").put("error_code","SYNTHETIC_FAILURE").putArray("recommended_products");if(outcome.equals("REJECTED"))value.path("trace").asObject().put("dispatches",0).putArray("provider_usage");status=switch(outcome){case "REJECTED"->503;case "FAILED"->502;default->504;};}
                }
            }
            byte[] bytes=malformed&&path.equals("/chat")?"proxy failure".getBytes(StandardCharsets.UTF_8):json.writeValueAsBytes(value);
            exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(status,bytes.length);try(var out=exchange.getResponseBody()){out.write(bytes);}finally{exchange.close();}
        });server.start();base="http://127.0.0.1:"+server.getAddress().getPort();
    }
    @AfterEach void stop(){server.stop(0);}
    String providerMode(){return "SYNTHETIC_NO_PAID_GRANT";}
    JsonNode capability(){var t=sample.path("trace");var cap=json.createObjectNode().put("protocol_version",2).put("engine_epoch","fixture-engine").put("config_epoch",t.path("config_epoch").asString()).put("provider_mode","SYNTHETIC_NO_PAID_GRANT").put("bge","OFF_CPU_CHECKPOINT").put("session_bootstrap",true).put("engine_version",t.path("engine_version").asString()).put("engine_sha256",t.path("engine_sha256").asString()).put("catalog_version",t.path("catalog_version").asString()).put("ai_revision",t.path("publication_revision").asLong());cap.set("fx_snapshot_id",t.path("fx_snapshot_id"));cap.set("artifact_identity",t.path("artifact_identity"));cap.putArray("allowed_pricing_modes").add("FIXED_VND");return cap;}
    AiChatV2Client client(){return new AiChatV2Client(base,"Authorization","Bearer "+"t".repeat(43),"fixture-engine",sample.path("trace").path("engine_sha256").asString(),sample.path("trace").path("config_epoch").asString());}
    JsonNode binding(){return json.createObjectNode().put("owner_boundary","synthetic-opaque").put("security_revision",1).put("engine_epoch","fixture-engine").put("config_epoch",sample.path("trace").path("config_epoch").asString()).put("catalog_version",sample.path("trace").path("catalog_version").asString()).put("publication_revision",sample.path("trace").path("publication_revision").asLong());}
    Set<AiChatClient.PricingMode> modes(){return Set.of(AiChatClient.PricingMode.FIXED_VND);}
    @Test void bootstrapIsSeparateAndTurnPreservesClientIdWithoutLegacyDowngrade(){
        var adapter=client();var ready=adapter.prepare();assertThat(posts).isEmpty();String id=adapter.bootstrap(ready,binding(),modes());assertThat(id).isEqualTo(sid);
        var input=new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC câu hỏi");var result=adapter.execute(ready,binding(),id,input,modes());assertThat(result.outcome()).isEqualTo("SUCCESS");
        assertThat(bootstraps).hasValue(1);assertThat(turns).hasValue(1);assertThat(posts).hasSize(2);assertThat(posts.get(0).has("message")).isFalse();
        assertThat(posts.get(1).path("client_turn_id").asString()).isEqualTo(input.clientTurnId());assertThat(posts.get(1).path("session_id").asString()).isEqualTo(sid);
        assertThat(AiChatV2Codec.names(posts.get(1))).containsExactlyInAnyOrder("protocol_version","binding","allowed_pricing_modes","session_id","client_turn_id","message");
    }
    @Test void blockedAdmissionNeverBootstrapsOrDispatches(){blocked=true;assertThatThrownBy(()->client().prepare()).isInstanceOf(ChatRequestException.class);assertThat(posts).isEmpty();}
    @Test void typedFailuresKeepOutcomeAndNeverAutoReplay(){for(String value:List.of("REJECTED","FAILED","UNKNOWN")){outcome=value;var adapter=client();var ready=adapter.prepare();String id=adapter.bootstrap(ready,binding(),modes());assertThat(adapter.execute(ready,binding(),id,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC"),modes()).outcome()).isEqualTo(value);}assertThat(turns).hasValue(3);}
    @Test void proxyBodyAfterDispatchStaysUnknownAndDoesNotFallback(){malformed=true;var adapter=client();var ready=adapter.prepare();String id=adapter.bootstrap(ready,binding(),modes());
        assertThatThrownBy(()->adapter.execute(ready,binding(),id,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC"),modes())).isInstanceOfSatisfying(AiChatException.class,e->assertThat(e.outcomeUnknown()).isTrue());assertThat(turns).hasValue(1);assertThat(bootstraps).hasValue(1);}
    @Test void changedCapabilityStopsBeforeBootstrapAndUnknownVersionsNeverNegotiateLegacy(){
        var adapter=client();var ready=adapter.prepare();changed=true;assertThatThrownBy(()->adapter.bootstrap(ready,binding(),modes())).hasMessage("AI_METADATA_MISMATCH");assertThat(posts).isEmpty();
        changed=false;sample.path("trace").asObject().put("engine_sha256","f".repeat(64));assertThatThrownBy(()->adapter.prepare()).hasMessage("AI_METADATA_MISMATCH");assertThat(posts).isEmpty();
    }
    @Test void aSingleDeadlineCoversCapabilityBootstrapAndPostAndNoHttpInTransaction(){
        var adapter=client();var ready=adapter.prepare();var expired=new AiChatV2Client.Prepared(ready.capability(),System.nanoTime()-1);
        assertThatThrownBy(()->adapter.bootstrap(expired,binding(),modes())).hasMessage("AI_TIMEOUT");assertThat(posts).isEmpty();
        TransactionSynchronizationManager.setActualTransactionActive(true);try{assertThatThrownBy(adapter::prepare).isInstanceOf(IllegalStateException.class);}finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
    }
}
