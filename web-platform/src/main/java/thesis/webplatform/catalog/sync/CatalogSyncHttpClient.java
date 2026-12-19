package thesis.webplatform.catalog.sync;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.catalog.CatalogSourceReader;

@Component
@ConditionalOnExpression("${thesis.catalog.sync-worker-enabled:false} or ${thesis.catalog.operator-enabled:false} or ${thesis.aiu07.operator-enabled:false}")
public final class CatalogSyncHttpClient {
    public static final int MAX_RESPONSE=1024*1024;
    private final URI base;
    private final String headerName,headerValue;
    private final HttpClient client;
    private final Duration requestTimeout,wholeTimeout;
    private final ObjectMapper json=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    @Autowired
    public CatalogSyncHttpClient(@Value("${thesis.ai.base-url}") String base,@Value("${thesis.ai.auth-header-name}") String name,@Value("${thesis.ai.auth-header-value}") String value){
        this(base,name,value,HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(),Duration.ofSeconds(90),Duration.ofSeconds(95));
    }
    CatalogSyncHttpClient(String base,String name,String value,HttpClient client,Duration requestTimeout,Duration wholeTimeout){
        try{
            this.base=URI.create(base);
            if(this.base.getHost()==null||this.base.getUserInfo()!=null||this.base.getQuery()!=null||this.base.getFragment()!=null||!List.of("","/").contains(this.base.getPath()))throw new IllegalArgumentException();
            String scheme=this.base.getScheme(),host=this.base.getHost();
            if(!"https".equals(scheme)&&!("http".equals(scheme)&&List.of("127.0.0.1","[::1]","::1").contains(host)))throw new IllegalArgumentException();
            if(name==null||!name.matches("[A-Za-z][A-Za-z0-9-]{0,63}")||Set.of("host","cookie","content-length","connection","content-type","accept","expect","upgrade").contains(name.toLowerCase(Locale.ROOT))||value==null||value.isBlank()||value.length()>4096||value.chars().anyMatch(c->c<32||c>126))throw new IllegalArgumentException();
            if(client.followRedirects()!=HttpClient.Redirect.NEVER||requestTimeout.isZero()||requestTimeout.isNegative()||wholeTimeout.compareTo(requestTimeout)<0)throw new IllegalArgumentException();
        }catch(IllegalArgumentException e){throw new CatalogSyncException("SYNC_CONFIG_INVALID");}
        this.headerName=name;this.headerValue=value;this.client=client;this.requestTimeout=requestTimeout;this.wholeTimeout=wholeTimeout;
    }
    public JsonNode execute(String version,String phase,int chunk,byte[] body){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Catalog HTTP must run outside database transaction.");
        CatalogFreezeService.uuid(version);
        String root="/internal/catalog/generations/"+version;
        String path=switch(phase){case "MANIFEST"->root+"/manifest";case "CHUNKS"->{if(chunk<0)throw new CatalogSyncException("SYNC_CHUNK_INVALID");yield root+"/chunks/"+chunk;}case "PREPARE"->root+"/prepare";case "STATUS"->root;case "ACTIVATE"->root+"/activate";case "ACTIVE"->"/internal/catalog/active";default->throw new CatalogSyncException("SYNC_PHASE_INVALID");};
        boolean get=Set.of("STATUS","ACTIVE").contains(phase);
        int limit=Set.of("PREPARE","ACTIVATE").contains(phase)?4096:CatalogFreezeService.MAX_BODY;
        if(!get&&(body==null||body.length==0||body.length>limit)||get&&body!=null)throw new CatalogSyncException("SYNC_BODY_SIZE_INVALID");
        // Uvicorn's loopback control listener speaks HTTP/1.1; h2c upgrade on PUT can be rejected before body parsing.
        var builder=HttpRequest.newBuilder(base.resolve(path)).version(HttpClient.Version.HTTP_1_1).timeout(requestTimeout).header("Accept","application/json").header(headerName,headerValue);
        switch(phase){case "MANIFEST","CHUNKS"->builder.header("Content-Type","application/json").PUT(HttpRequest.BodyPublishers.ofByteArray(body));case "PREPARE","ACTIVATE"->builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));case "STATUS","ACTIVE"->builder.GET();}
        var future=client.sendAsync(builder.build(),info->new LimitedBody());
        try{
            var response=future.get(wholeTimeout.toMillis(),TimeUnit.MILLISECONDS);int status=response.statusCode();
            if(status==429||status>=500&&status<=599)throw new CatalogSyncException("SYNC_REMOTE_TEMPORARY",true);
            if(status!=200&&!(status==202&&Set.of("MANIFEST","PREPARE").contains(phase)))throw new CatalogSyncException(status==401||status==403?"SYNC_AUTH_REJECTED":status==409?"SYNC_REMOTE_CONFLICT":"SYNC_HTTP_REJECTED");
            // Chunk response shape is unspecified; success is the exact idempotent PUT ACK, not readiness.
            if(phase.equals("CHUNKS"))return null;
            String type=response.headers().firstValue("Content-Type").orElse("").split(";",2)[0].trim();
            if(!type.equalsIgnoreCase("application/json"))throw new CatalogSyncException("SYNC_CONTENT_TYPE_INVALID");
            String text;
            try{text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(response.body())).toString();}
            catch(CharacterCodingException e){throw new CatalogSyncException("SYNC_UTF8_INVALID");}
            try{var node=json.readTree(text);if(node==null||!node.isObject())throw new CatalogSyncException("SYNC_RESPONSE_INVALID");return node;}
            catch(CatalogSyncException e){throw e;}catch(RuntimeException e){throw new CatalogSyncException("SYNC_RESPONSE_INVALID");}
        }catch(TimeoutException e){future.cancel(true);throw new CatalogSyncException("SYNC_TIMEOUT",true);}
        catch(InterruptedException e){future.cancel(true);Thread.currentThread().interrupt();throw new CatalogSyncException("SYNC_INTERRUPTED",true);}
        catch(ExecutionException e){future.cancel(true);if(e.getCause() instanceof CatalogSyncException failure)throw failure;throw new CatalogSyncException("SYNC_NETWORK_FAILURE",true);}
    }
    public static void validateStatus(JsonNode node,String version,String job,String hash){
        if(node==null||!node.isObject()||!node.path("version").isString()||!node.path("job_id").isString()||!node.path("manifest_sha256").isString()||!node.path("state").isString()
                ||!node.path("version").asString().equals(version)||!node.path("job_id").asString().equals(job)||!node.path("manifest_sha256").asString().equals(hash)
                ||!Set.of("ACCEPTED","UPLOADING","PREPARING","READY","ACTIVE","FAILED").contains(node.path("state").asString()))throw new CatalogSyncException("SYNC_STATUS_MISMATCH");
    }
    public static void validateActive(JsonNode node){
        if(node==null||!node.isObject()||!node.path("revision").isIntegralNumber()||!node.path("revision").canConvertToLong()||node.path("revision").asLong()<0
                ||!node.has("active_version")||!node.has("manifest_sha256")||!node.has("fx_snapshot_id")||!node.has("proof"))throw new CatalogSyncException("SYNC_ACTIVE_RESPONSE_INVALID");
        if(node.path("active_version").isNull()){
            if(!"BOOTSTRAP".equals(node.path("state").asString())||!node.path("manifest_sha256").isNull()||!node.path("fx_snapshot_id").isNull()||!node.path("proof").isNull())throw new CatalogSyncException("SYNC_ACTIVE_RESPONSE_INVALID");
        }else{
            if(!node.path("active_version").isString()||!"ACTIVE".equals(node.path("state").asString())||!node.path("manifest_sha256").isString()||!node.path("manifest_sha256").asString().matches("[a-f0-9]{64}")
                    ||!node.path("proof").isObject()||!node.path("active_version").equals(node.path("proof").path("version"))||!node.path("manifest_sha256").equals(node.path("proof").path("manifest_sha256"))
                    ||!node.path("fx_snapshot_id").equals(node.path("proof").path("pricing").path("fx_snapshot_id"))||!(node.path("fx_snapshot_id").isNull()||node.path("fx_snapshot_id").isString()))throw new CatalogSyncException("SYNC_ACTIVE_RESPONSE_INVALID");
            CatalogFreezeService.uuid(node.path("active_version").asString());if(!node.path("fx_snapshot_id").isNull())CatalogFreezeService.uuid(node.path("fx_snapshot_id").asString());
        }
    }
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream body=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return result;}
        public void onSubscribe(Flow.Subscription subscription){this.subscription=subscription;subscription.request(1);}
        public void onNext(List<ByteBuffer> buffers){
            long count=buffers.stream().mapToLong(ByteBuffer::remaining).sum();
            if(body.size()+count>MAX_RESPONSE){subscription.cancel();result.completeExceptionally(new CatalogSyncException("SYNC_RESPONSE_SIZE_INVALID"));return;}
            for(var buffer:buffers){byte[] bytes=new byte[buffer.remaining()];buffer.get(bytes);body.writeBytes(bytes);}subscription.request(1);
        }
        public void onError(Throwable error){result.completeExceptionally(error);}
        public void onComplete(){result.complete(body.toByteArray());}
    }
}
