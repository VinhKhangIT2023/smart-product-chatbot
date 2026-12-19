package thesis.webplatform.catalog.sync;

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
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

class CatalogSyncHttpClientTest {
    private HttpServer server;
    private ExecutorService executor;
    private String base;
    private final String version=UUID.randomUUID().toString(),job=UUID.randomUUID().toString(),hash="a".repeat(64);
    @BeforeEach void start() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);executor=Executors.newCachedThreadPool();server.setExecutor(executor);server.start();base="http://127.0.0.1:"+server.getAddress().getPort();
    }
    @AfterEach void stop() throws Exception {server.stop(0);executor.shutdownNow();assertThat(executor.awaitTermination(10,TimeUnit.SECONDS)).isTrue();}
    private CatalogSyncHttpClient client(){return new CatalogSyncHttpClient(base,"X-Test-Service","synthetic-only",HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),Duration.ofSeconds(2),Duration.ofSeconds(3));}
    private String status(String state){return "{\"version\":\""+version+"\",\"job_id\":\""+job+"\",\"manifest_sha256\":\""+hash+"\",\"state\":\""+state+"\"}";}
    private void respond(int code,String type,byte[] bytes){server.createContext("/",exchange->{exchange.getResponseHeaders().add("Content-Type",type);exchange.sendResponseHeaders(code,bytes.length);try(var output=exchange.getResponseBody()){output.write(bytes);}});}
    @Test void sendsExactFrozenBytesAndContractMethodsWithoutAnyActivation() throws Exception {
        var calls=new ArrayList<String>();byte[] body="{\"products\":[{\"title\":\"Tên 🍚\"}]}".getBytes(StandardCharsets.UTF_8);
        server.createContext("/",exchange->{assertThat(exchange.getRequestHeaders().getFirst("X-Test-Service")).isEqualTo("synthetic-only");calls.add(exchange.getRequestMethod()+" "+exchange.getRequestURI().getPath());assertThat(exchange.getRequestBody().readAllBytes()).isEqualTo(exchange.getRequestMethod().equals("GET")?new byte[0]:body);byte[] reply=status("PREPARING").getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,reply.length);try(var output=exchange.getResponseBody()){output.write(reply);}});
        var http=client();for(String phase:List.of("MANIFEST","CHUNKS","PREPARE","STATUS"))http.execute(version,phase,0,phase.equals("STATUS")?null:body);
        assertThat(calls).containsExactly("PUT /internal/catalog/generations/"+version+"/manifest","PUT /internal/catalog/generations/"+version+"/chunks/0","POST /internal/catalog/generations/"+version+"/prepare","GET /internal/catalog/generations/"+version);
    }
    @Test void productionClientDoesNotSendH2cUpgradeWithFrozenPutBody(){
        byte[] body=new byte[65536];Arrays.fill(body,(byte)'x');
        server.createContext("/",exchange->{
            assertThat(exchange.getProtocol()).isEqualTo("HTTP/1.1");
            assertThat(exchange.getRequestHeaders().getFirst("Upgrade")).isNull();
            assertThat(exchange.getRequestHeaders().getFirst("HTTP2-Settings")).isNull();
            assertThat(exchange.getRequestBody().readAllBytes()).isEqualTo(body);
            byte[] reply=status("ACCEPTED").getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(202,reply.length);try(var output=exchange.getResponseBody()){output.write(reply);}
        });
        var http=new CatalogSyncHttpClient(base,"X-Test-Service","synthetic-only");
        assertThat(http.execute(version,"MANIFEST",0,body).path("state").asString()).isEqualTo("ACCEPTED");
    }
    @Test void activationUsesBoundedCommandAndActiveIsGetWithNoBody(){
        var calls=new ArrayList<String>();byte[] command="{}".getBytes(StandardCharsets.UTF_8);
        server.createContext("/",exchange->{calls.add(exchange.getRequestMethod()+" "+exchange.getRequestURI().getPath());assertThat(exchange.getRequestBody().readAllBytes()).isEqualTo(exchange.getRequestMethod().equals("GET")?new byte[0]:command);byte[] reply="{}".getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,reply.length);try(var out=exchange.getResponseBody()){out.write(reply);}});
        var http=client();http.execute(version,"ACTIVATE",0,command);http.execute(version,"ACTIVE",0,null);
        assertThat(calls).containsExactly("POST /internal/catalog/generations/"+version+"/activate","GET /internal/catalog/active");
        assertThatThrownBy(()->http.execute(version,"ACTIVATE",0,new byte[4097])).hasMessage("SYNC_BODY_SIZE_INVALID");
        assertThatThrownBy(()->http.execute(version,"PREPARE",0,new byte[4097])).hasMessage("SYNC_BODY_SIZE_INVALID");
        assertThatThrownBy(()->http.execute(version,"ACTIVE",0,command)).hasMessage("SYNC_BODY_SIZE_INVALID");
    }
    @Test void bootstrapActiveEnvelopeMustNotHidePointerProofOrFx(){
        var json=new ObjectMapper();var node=json.createObjectNode().putNull("active_version").putNull("manifest_sha256").putNull("fx_snapshot_id").putNull("proof").put("state","BOOTSTRAP").put("revision",0);
        CatalogSyncHttpClient.validateActive(node);node.put("manifest_sha256",hash);assertThatThrownBy(()->CatalogSyncHttpClient.validateActive(node)).hasMessage("SYNC_ACTIVE_RESPONSE_INVALID");
    }
    @Test void rejectsRedirectAuthAndOversizedBodiesWithSafeErrors(){
        respond(302,"text/plain","private error not copied".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(()->client().execute(version,"STATUS",0,null)).hasMessage("SYNC_HTTP_REJECTED");
        server.removeContext("/");respond(401,"text/plain","secret-key".getBytes(StandardCharsets.UTF_8));assertThatThrownBy(()->client().execute(version,"STATUS",0,null)).hasMessage("SYNC_AUTH_REJECTED").hasMessageNotContaining("secret-key");
        server.removeContext("/");respond(200,"application/json",new byte[CatalogSyncHttpClient.MAX_RESPONSE+1]);assertThatThrownBy(()->client().execute(version,"STATUS",0,null)).hasMessage("SYNC_RESPONSE_SIZE_INVALID");
    }
    @Test void rejectsMalformedUtf8DuplicateKeysTrailingJsonAndMetadataMismatch(){
        for(byte[] bytes:List.of(new byte[]{(byte)0xc3,0x28},"{\"state\":1,\"state\":2}".getBytes(StandardCharsets.UTF_8),"{} {}".getBytes(StandardCharsets.UTF_8))){respond(200,"application/json",bytes);assertThatThrownBy(()->client().execute(version,"STATUS",0,null)).isInstanceOf(CatalogSyncException.class);server.removeContext("/");}
        var json=new ObjectMapper();CatalogSyncHttpClient.validateStatus(json.readTree(status("READY")),version,job,hash);
        assertThatThrownBy(()->CatalogSyncHttpClient.validateStatus(json.readTree(status("READY")),version,job,"b".repeat(64))).hasMessage("SYNC_STATUS_MISMATCH");
        assertThatThrownBy(()->CatalogSyncHttpClient.validateStatus(json.readTree(status("UNKNOWN")),version,job,hash)).hasMessage("SYNC_STATUS_MISMATCH");
    }
    @Test void wholeDeadlineIncludesHungResponseBodyAndDoesNotRetry(){
        var count=new AtomicInteger();server.createContext("/",exchange->{count.incrementAndGet();exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(200,500);try(var output=exchange.getResponseBody()){output.write('{');output.flush();Thread.sleep(1000);}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        var http=new CatalogSyncHttpClient(base,"X-Test-Service","synthetic-only",HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),Duration.ofMillis(200),Duration.ofMillis(300));
        assertThatThrownBy(()->http.execute(version,"STATUS",0,null)).hasMessage("SYNC_TIMEOUT");assertThat(count).hasValue(1);
    }
    @Test void refusesUnsafeConfigurationAndHttpInsideTransaction(){
        for(String url:List.of("http://example.invalid","http://localhost:8000","https://user:secret@example.invalid","https://example.invalid/path","https://example.invalid?query=1"))assertThatThrownBy(()->new CatalogSyncHttpClient(url,"X-Test-Service","synthetic-only")).hasMessage("SYNC_CONFIG_INVALID");
        assertThatThrownBy(()->new CatalogSyncHttpClient(base,"Host","bad")).hasMessage("SYNC_CONFIG_INVALID");
        TransactionSynchronizationManager.setActualTransactionActive(true);try{assertThatThrownBy(()->client().execute(version,"STATUS",0,null)).isInstanceOf(IllegalStateException.class);}finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
    }
}
