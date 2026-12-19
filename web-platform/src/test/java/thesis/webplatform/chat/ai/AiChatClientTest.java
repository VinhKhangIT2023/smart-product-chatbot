package thesis.webplatform.chat.ai;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.chat.ChatInput;
import static org.assertj.core.api.Assertions.*;
import static thesis.webplatform.chat.ai.AiChatClient.PricingMode.*;

class AiChatClientTest {
    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private final AtomicInteger calls=new AtomicInteger();
    private final JsonMapper json=JsonMapper.builder().build();
    private final String version="abcdef01-2345-4678-9234-abcdef012345",fx="abcdef02-2345-4678-9234-abcdef012345";
    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);executor=Executors.newCachedThreadPool();server.setExecutor(executor);server.start();base="http://127.0.0.1:"+server.getAddress().getPort();
    }
    @AfterEach void stop() throws Exception {if(server!=null)server.stop(0);if(executor!=null){executor.shutdownNow();assertThat(executor.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}}
    private AiChatClient client(){return new AiChatClient(base,"X-Test-Service","synthetic-only",HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build(),Duration.ofSeconds(2),Duration.ofSeconds(3));}
    private AiChatClient.Request request(){return new AiChatClient.Request(new ChatInput(version,"Tôi cần đồ bếp 🍚"),null,version,fx,Set.of(USD_DERIVED,FIXED_VND));}
    private tools.jackson.databind.node.ObjectNode response(){
        var body=json.createObjectNode().put("session_id","synthetic-ai-context").put("reply","Gợi ý tổng hợp cho kiểm thử").put("action","SEARCH_PRODUCTS").put("catalog_version",version).put("fx_snapshot_id",fx);
        body.putObject("slots").put("category","đồ bếp").putNull("brand").putArray("size_space").add(10).add(20);var items=body.putArray("recommended_products");items.addObject().put("product_id","B_SOURCE_1").put("match_type","near").put("near_reason","Giá cao hơn nhu cầu tổng hợp").put("_similarity_score",0.75).put("price_vnd_estimate",26000);items.addObject().put("product_id","UNKNOWN_ID");return body;
    }
    private void respond(int status,String type,byte[] bytes){server.createContext("/",exchange->{calls.incrementAndGet();exchange.getRequestBody().readAllBytes();exchange.getResponseHeaders().add("Content-Type",type);exchange.sendResponseHeaders(status,bytes.length);try(var output=exchange.getResponseBody()){output.write(bytes);}finally{exchange.close();}});}
    private void respond(tools.jackson.databind.JsonNode body){respond(200,"application/json; charset=UTF-8",json.writeValueAsBytes(body));}
    private void reset(){server.removeContext("/");}
    @Test void standingAdmissionIsGetOnlyAndKnownRejectionPreservesDraftBeforeClaim(){
        server.createContext("/chat/admission",exchange->{
            calls.incrementAndGet();assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            assertThat(exchange.getRequestHeaders().getFirst("X-Test-Service")).isEqualTo("synthetic-only");
            byte[] body="{\"available\":false,\"code\":\"STANDING_PROVIDER_COOLDOWN\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();
        });
        assertThatThrownBy(()->client().checkAdmission()).isInstanceOfSatisfying(thesis.webplatform.chat.ChatRequestException.class,e->{assertThat(e.code()).isEqualTo("CHAT_PROVIDER_NOT_READY");assertThat(e.getMessage()).contains("60 giây","chưa được gửi");});
        assertThat(calls.get()).isEqualTo(1);
    }
    @Test void postsOnlyTargetFieldsAndKeepsOrderNullableFactsAndContextBoundary() throws Exception {
        var captured=new AtomicReference<tools.jackson.databind.JsonNode>();var header=new AtomicReference<String>();var method=new AtomicReference<String>();var path=new AtomicReference<String>();
        server.createContext("/",exchange->{calls.incrementAndGet();method.set(exchange.getRequestMethod());path.set(exchange.getRequestURI().getPath());header.set(exchange.getRequestHeaders().getFirst("X-Test-Service"));captured.set(json.readTree(exchange.getRequestBody().readAllBytes()));byte[] bytes=json.writeValueAsBytes(response());exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);try(var output=exchange.getResponseBody()){output.write(bytes);}finally{exchange.close();}});
        var result=client().execute(request());assertThat(calls).hasValue(1);assertThat(method.get()).isEqualTo("POST");assertThat(path.get()).isEqualTo("/chat");assertThat(header.get()).isEqualTo("synthetic-only");assertThat(captured.get().size()).isEqualTo(4);
        assertThat(captured.get().path("session_id").isNull()).isTrue();assertThat(captured.get().path("message").asString()).isEqualTo("Tôi cần đồ bếp 🍚");assertThat(captured.get().path("catalog_version").asString()).isEqualTo(version);assertThat(captured.get().path("allowed_pricing_modes").toString()).isEqualTo("[\"USD_DERIVED\",\"FIXED_VND\"]");
        assertThat(result.recommendations()).extracting(AiChatClient.Recommendation::productId).containsExactly("B_SOURCE_1","UNKNOWN_ID");assertThat(result.recommendations().get(0).similarityScore()).isEqualByComparingTo("0.75");assertThat(result.recommendations().get(1).matchType()).isNull();assertThat(result.slots().path("brand").isNull()).isTrue();assertThat(result.slots().path("size_space").isArray()).isTrue();assertThat(result.contextChanged(request())).isFalse();
        var continuation=new AiChatClient.Request(request().input(),"old-context",version,fx,Set.of(FIXED_VND));assertThat(result.contextChanged(continuation)).isTrue();
        result.slots().asObject().remove("category");assertThat(result.slots().has("category")).isTrue();assertThat(result.toString()).doesNotContain("Gợi ý",version,"synthetic-ai-context");assertThat(result.recommendations().get(0).toString()).doesNotContain("Giá cao");assertThat(request().toString()).doesNotContain("Tôi cần");
    }
    @Test void rejectsBaselineMissingOrDifferentCatalogAndFxMetadata(){
        for(var invalid:List.of(response().without("catalog_version"),response().without("fx_snapshot_id"),response().put("catalog_version",fx),response().putNull("fx_snapshot_id"),response().put("fx_snapshot_id",version))){respond(invalid);assertThatThrownBy(()->client().execute(request())).hasMessage("AI_METADATA_MISMATCH");reset();}
        var fixed=new AiChatClient.Request(request().input(),null,version,null,Set.of(FIXED_VND));respond(response().putNull("fx_snapshot_id"));assertThat(client().execute(fixed).fxSnapshotId()).isNull();
    }
    @Test void malformedUtf8JsonTypesActionsAndTextCannotBecomeValidResults(){
        for(byte[] body:List.of(new byte[]{(byte)0xc3,0x28},"{} {}".getBytes(StandardCharsets.UTF_8),"{\"reply\":1,\"reply\":2}".getBytes(StandardCharsets.UTF_8))){respond(200,"application/json",body);assertThatThrownBy(()->client().execute(request())).isInstanceOf(AiChatException.class);reset();}
        for(var invalid:List.of(response().put("reply",""),response().put("reply","\ud800"),response().put("action","FAKE_ACTION"),response().put("session_id"," "),response().put("slots","not object"),response().put("recommended_products","not array"))){respond(invalid);assertThatThrownBy(()->client().execute(request())).hasMessage("AI_RESPONSE_INVALID");reset();}
        var invalid=response();invalid.withArray("recommended_products").get(0).asObject().put("_similarity_score","not-number");respond(invalid);assertThatThrownBy(()->client().execute(request())).hasMessage("AI_RESPONSE_INVALID");reset();
        invalid=response();invalid.withArray("recommended_products").get(0).asObject().put("_similarity_score",new java.math.BigDecimal("1e999"));respond(invalid);assertThatThrownBy(()->client().execute(request())).hasMessage("AI_RESPONSE_INVALID");reset();
        invalid=response();invalid.get("slots").asObject().put("color","secret\0");respond(invalid);assertThatThrownBy(()->client().execute(request())).hasMessage("AI_RESPONSE_INVALID");
    }
    @Test void sourceErrorMarkersAreSanitizedWithoutClaimingAllProviderFailuresAreDetectable(){
        for(String reply:List.of("[Lỗi gọi Qwen API: secret-key/private-path]","[Chưa cấu hình QWEN_API_KEY trong .env nên chưa sinh được phản hồi tự nhiên.]","Xin lỗi, hệ thống tư vấn đang bận xử lý, bạn vui lòng nhắn lại câu hỏi hoặc thử lại sau giây lát nhé.")){respond(response().put("reply",reply));var result=client().execute(request());assertThat(result.sourceErrorMarker()).isTrue();assertThat(result.reply()).doesNotContain("secret-key","private-path","QWEN_API_KEY",".env");reset();}
        respond(response().put("reply","Một phản hồi không có marker"));assertThat(client().execute(request()).sourceErrorMarker()).isFalse();
    }
    @Test void redirectsHttpFailureOversizeAndContentTypeFailClosedWithoutReplayOrPrivateBody(){
        for(int status:List.of(302,401,403,409,429,500)){respond(status,"text/plain","secret upstream failure".getBytes(StandardCharsets.UTF_8));int before=calls.get();assertThatThrownBy(()->client().execute(request())).isInstanceOf(AiChatException.class).hasMessageNotContaining("secret").satisfies(e->assertThat(((AiChatException)e).outcomeUnknown()).isTrue());assertThat(calls).hasValue(before+1);reset();}
        respond(200,"application/json",new byte[AiChatClient.MAX_RESPONSE+1]);assertThatThrownBy(()->client().execute(request())).hasMessage("AI_RESPONSE_SIZE_INVALID");reset();
        for(String type:List.of("text/html","application/json; charset=ISO-8859-1","application/json; charset=not-a-charset")){respond(200,type,json.writeValueAsBytes(response()));assertThatThrownBy(()->client().execute(request())).hasMessage("AI_CONTENT_TYPE_INVALID");reset();}
    }
    @Test void wholeDeadlineCoversHungBodyAndOnePostCannotBeAutomaticallyRepeated(){
        server.createContext("/",exchange->{calls.incrementAndGet();exchange.getRequestBody().readAllBytes();exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,500);try(var output=exchange.getResponseBody()){output.write('{');output.flush();Thread.sleep(1500);}catch(InterruptedException e){Thread.currentThread().interrupt();}finally{exchange.close();}});
        var http=new AiChatClient(base,"X-Test-Service","synthetic-only",HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),Duration.ofMillis(300),Duration.ofMillis(400));assertThatThrownBy(()->http.execute(request())).hasMessage("AI_TIMEOUT");assertThat(calls).hasValue(1);
    }
    @Test void invalidConfigurationRequestAndTransactionAreRejectedBeforeAnyHttp(){
        for(String url:List.of("http://example.invalid","http://localhost:8000","https://user:secret@example.invalid","https://example.invalid/path","https://example.invalid?query=1","https://example.invalid#fragment"))assertThatThrownBy(()->new AiChatClient(url,"X-Test-Service","synthetic-only")).hasMessage("AI_CONFIG_INVALID");
        assertThatThrownBy(()->new AiChatClient(base,"Host","secret")).hasMessage("AI_CONFIG_INVALID");assertThatThrownBy(()->new AiChatClient(base,"X-Test-Service","secret\nvalue")).hasMessage("AI_CONFIG_INVALID");
        assertThatThrownBy(()->new AiChatClient.Request(request().input(),null,version,null,Set.of(USD_DERIVED))).hasMessage("AI_REQUEST_INVALID");assertThatThrownBy(()->new AiChatClient.Request(request().input(),null,version,fx,Set.of())).hasMessage("AI_REQUEST_INVALID");
        TransactionSynchronizationManager.setActualTransactionActive(true);try{assertThatThrownBy(()->client().execute(request())).isInstanceOf(IllegalStateException.class);}finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
        assertThat(calls).hasValue(0);
    }
    @Test void boundsSnapshotWorkWithoutPaddingTruncatingOrChangingReturnedRanks(){
        var body=response();var items=body.putArray("recommended_products");
        for(int i=0;i<AiChatClient.MAX_RECOMMENDATIONS;i++)items.addObject().put("product_id","ID_"+i);
        respond(body);assertThat(client().execute(request()).recommendations()).hasSize(100);reset();
        items.addObject().put("product_id","ONE_TOO_MANY");respond(body);
        assertThatThrownBy(()->client().execute(request())).hasMessage("AI_RESPONSE_INVALID").satisfies(e->assertThat(((AiChatException)e).outcomeUnknown()).isTrue());
        assertThat(calls).hasValue(2);
    }
}
