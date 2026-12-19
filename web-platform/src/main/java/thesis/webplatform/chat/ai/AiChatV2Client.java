package thesis.webplatform.chat.ai;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.chat.*;
import static thesis.webplatform.chat.ai.AiChatException.Code.*;

/** Explicit protocol2 only. No downgrade, redirect or application-level POST retry. */
public final class AiChatV2Client {
    public enum Composition {
        CPU_SYNTHETIC, BGE_SYNTHETIC, BGE_LIVE, BGE_SERIAL_SYNTHETIC, BGE_SERIAL_LIVE;
        public boolean serial(){return this==BGE_SERIAL_SYNTHETIC||this==BGE_SERIAL_LIVE;}
        public boolean live(){return this==BGE_LIVE||this==BGE_SERIAL_LIVE;}
        public int wholeSeconds(){return serial()?435:95;}
        public int httpSeconds(){return serial()?430:90;}
        public int leaseSeconds(){return serial()?480:120;}
        public String engineVersion(){return this==CPU_SYNTHETIC?"aiu04-cpu-v1":serial()?"aiu06-bge-serial-v1":"aiu06-bge-v1";}
        public String bgeFlag(){return this==CPU_SYNTHETIC?"OFF_CPU_CHECKPOINT":serial()?"BGE_V2_M3_CPU_FP32_SERIAL":"BGE_V2_M3_CPU_FP32";}
    }
    public boolean serial(){return composition.serial();}
    public record Prepared(JsonNode capability,long deadline) {
        public Prepared {capability=capability.deepCopy();}
        @Override public JsonNode capability(){return capability.deepCopy();}
        @Override public String toString(){return "AiV2Prepared[redacted]";}
    }
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final Set<String> CAPABILITY=Set.of("protocol_version","engine_epoch","config_epoch","provider_mode","bge","session_bootstrap",
            "engine_version","engine_sha256","catalog_version","ai_revision","fx_snapshot_id","artifact_identity","allowed_pricing_modes");
    private final URI base;private final String header,token,engineEpoch,engineHash,configEpoch;
    private final HttpClient http;
    private final Composition composition;
    public AiChatV2Client(String base,String header,String token,String engineEpoch,String engineHash,String configEpoch){
        this(base,header,token,engineEpoch,engineHash,configEpoch,HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build());
    }
    AiChatV2Client(String base,String header,String token,String engineEpoch,String engineHash,String configEpoch,HttpClient http){
        this(base,header,token,engineEpoch,engineHash,configEpoch,Composition.CPU_SYNTHETIC,http);
    }
    public AiChatV2Client(String base,String header,String token,String engineEpoch,String engineHash,String configEpoch,Composition composition){
        this(base,header,token,engineEpoch,engineHash,configEpoch,composition,HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build());
    }
    AiChatV2Client(String base,String header,String token,String engineEpoch,String engineHash,String configEpoch,Composition composition,HttpClient http){
        new AiChatClient(base,header,token,http,Duration.ofSeconds(90),Duration.ofSeconds(95)); // Same URL/header/TLS policy, no extra transport.
        if(!"Authorization".equalsIgnoreCase(header)||!token.startsWith("Bearer ")||engineEpoch==null||!engineEpoch.matches("[A-Za-z0-9_.-]{1,128}")
                ||engineHash==null||!engineHash.matches("[0-9a-f]{64}")||configEpoch==null||!configEpoch.matches("[A-Za-z0-9_.-]{1,128}")||http.followRedirects()!=HttpClient.Redirect.NEVER)throw new AiChatException(CONFIG_INVALID);
        if(composition==null)throw new AiChatException(CONFIG_INVALID);
        this.base=URI.create(base);this.header=header;this.token=token;this.engineEpoch=engineEpoch;this.engineHash=engineHash;this.configEpoch=configEpoch;this.http=http;this.composition=composition;
    }
    public Prepared prepare(){
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(composition.wholeSeconds());
        var cap=capability(deadline);
        var reply=exchange("/chat/admission",null,deadline,true);
        if(reply.statusCode()!=200)throw unavailable();var gate=AiChatV2Codec.parse(reply.body());
        AiChatV2Codec.keys(gate,Set.of("protocol_version","engine_epoch","config_epoch","provider_mode","available","code"));
        AiChatV2Codec.integer(gate.path("protocol_version"),2,2);
        if(!gate.path("engine_epoch").equals(cap.path("engine_epoch"))||!gate.path("config_epoch").equals(cap.path("config_epoch"))
                ||!gate.path("provider_mode").equals(cap.path("provider_mode"))||!gate.path("available").isBoolean()||!gate.path("code").isString())throw unavailable();
        if(!gate.path("available").asBoolean()||!gate.path("code").asString().equals("READY"))throw unavailable();
        return new Prepared(cap,deadline);
    }
    public void recheck(Prepared prepared){if(!capability(prepared.deadline()).equals(prepared.capability()))throw new AiChatException(METADATA_MISMATCH);}
    public String bootstrap(Prepared prepared,JsonNode binding,Set<AiChatClient.PricingMode> modes){
        recheck(prepared);var body=baseBody(binding,modes);
        var response=exchange("/chat/sessions",JSON.writeValueAsBytes(body),prepared.deadline(),false);
        if(response.statusCode()!=200)throw new AiChatException(HTTP_REJECTED);
        var result=AiChatV2Codec.parse(response.body());AiChatV2Codec.keys(result,Set.of("protocol_version","outcome","session_id","context_changed"));
        AiChatV2Codec.integer(result.path("protocol_version"),2,2);
        if(!result.path("outcome").asString().equals("SUCCESS")||!result.path("context_changed").isBoolean()||!result.path("context_changed").asBoolean()
                ||!AiChatV2Codec.uuid(result.path("session_id").asString()))throw new AiChatException(RESPONSE_INVALID);
        return result.path("session_id").asString();
    }
    public AiChatV2Codec.Decoded execute(Prepared prepared,JsonNode binding,String sid,ChatInput input,Set<AiChatClient.PricingMode> modes){
        if(!AiChatV2Codec.uuid(sid)||input==null)throw new AiChatException(REQUEST_INVALID);
        var body=baseBody(binding,modes).put("session_id",sid).put("client_turn_id",input.clientTurnId()).put("message",input.message());
        var response=exchange("/chat",JSON.writeValueAsBytes(body),prepared.deadline(),false);
        var cap=prepared.capability();var expected=new AiChatV2Codec.Expected(sid,cap.path("engine_version").asString(),engineHash,configEpoch,
                cap.path("catalog_version").asString(),cap.path("fx_snapshot_id").isNull()?null:cap.path("fx_snapshot_id").asString(),
                cap.path("ai_revision").longValue(),cap.path("artifact_identity"),modes);
        var result=AiChatV2Codec.decode(response.body(),response.statusCode(),expected);
        String layer=composition.live()?"GUARDED_PROVIDER":composition==Composition.CPU_SYNTHETIC?"SYNTHETIC_PROVIDER_CPU_CHECKPOINT":"SYNTHETIC_PROVIDER_BGE";
        if(!result.body().path("trace").path("layer").asString().equals(layer))throw new AiChatException(METADATA_MISMATCH);
        recheck(prepared);if(System.nanoTime()>=prepared.deadline())throw new AiChatException(TIMEOUT);return result;
    }
    private tools.jackson.databind.node.ObjectNode baseBody(JsonNode binding,Set<AiChatClient.PricingMode> modes){
        var node=JSON.createObjectNode().put("protocol_version",2);node.set("binding",binding.deepCopy());
        var array=node.putArray("allowed_pricing_modes");for(var mode:AiChatClient.PricingMode.values())if(modes.contains(mode))array.add(mode.name());return node;
    }
    private JsonNode capability(long deadline){
        var response=exchange("/chat/capabilities",null,deadline,true);if(response.statusCode()!=200)throw unavailable();
        var cap=AiChatV2Codec.parse(response.body());AiChatV2Codec.keys(cap,CAPABILITY);AiChatV2Codec.integer(cap.path("protocol_version"),2,2);
        if(!engineEpoch.equals(cap.path("engine_epoch").asString())||!engineHash.equals(cap.path("engine_sha256").asString())||!configEpoch.equals(cap.path("config_epoch").asString())
                ||!cap.path("engine_version").isString()||!cap.path("engine_version").asString().equals(composition.engineVersion())||!cap.path("session_bootstrap").isBoolean()||!cap.path("session_bootstrap").asBoolean()
                ||!cap.path("provider_mode").asString().equals(composition.live()?"GUARDED_SHARED_LEDGER":"SYNTHETIC_NO_PAID_GRANT")||!cap.path("bge").asString().equals(composition.bgeFlag())
                ||!AiChatV2Codec.uuid(cap.path("catalog_version").asString())||!cap.path("fx_snapshot_id").isNull()&&!AiChatV2Codec.uuid(cap.path("fx_snapshot_id").asString())||!cap.path("artifact_identity").isObject())throw new AiChatException(METADATA_MISMATCH);
        AiChatV2Codec.integer(cap.path("ai_revision"),0,Long.MAX_VALUE);
        AiChatV2Codec.artifact(cap.path("artifact_identity"));
        if(cap.path("artifact_identity").has("reranker")!=(composition!=Composition.CPU_SYNTHETIC))throw new AiChatException(METADATA_MISMATCH);
        if(composition!=Composition.CPU_SYNTHETIC && thesis.webplatform.catalog.sync.CatalogBgeProofVerifier.isSerial(cap.path("artifact_identity").path("reranker"))!=composition.serial())throw new AiChatException(METADATA_MISMATCH);
        var modes=cap.path("allowed_pricing_modes");if(!modes.isArray()||modes.isEmpty()||modes.size()>2)throw new AiChatException(RESPONSE_INVALID);
        var seen=new HashSet<String>();for(var mode:modes)if(!mode.isString()||!Set.of("FIXED_VND","USD_DERIVED").contains(mode.asString())||!seen.add(mode.asString()))throw new AiChatException(RESPONSE_INVALID);
        return cap;
    }
    private HttpResponse<byte[]> exchange(String path,byte[] body,long deadline,boolean metadata){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Chat HTTP must run outside database transaction.");
        long remaining=deadline-System.nanoTime();if(remaining<=0)throw new AiChatException(TIMEOUT);
        if(body!=null&&body.length>32768)throw new AiChatException(REQUEST_INVALID);
        var builder=HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofNanos(Math.min(remaining,TimeUnit.SECONDS.toNanos(metadata?3:composition.httpSeconds())))).header(header,token).header("Accept","application/json");
        if(body==null)builder.GET();else builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        CompletableFuture<HttpResponse<byte[]>> future;
        try{future=http.sendAsync(builder.build(),info->new AiChatClient.LimitedBody());}catch(RuntimeException failure){throw new AiChatException(NETWORK_FAILURE);}
        try{
            var response=future.get(Math.min(remaining,TimeUnit.SECONDS.toNanos(metadata?4:composition.wholeSeconds())),TimeUnit.NANOSECONDS);
            var type=MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElse(""));
            if(!type.getType().equals("application")||!type.getSubtype().equals("json")||type.getCharset()!=null&&!type.getCharset().equals(StandardCharsets.UTF_8))throw new AiChatException(CONTENT_TYPE_INVALID);
            return response;
        }catch(TimeoutException failure){future.cancel(true);throw new AiChatException(TIMEOUT);}
        catch(InterruptedException failure){future.cancel(true);Thread.currentThread().interrupt();throw new AiChatException(INTERRUPTED);}
        catch(ExecutionException failure){future.cancel(true);if(failure.getCause() instanceof AiChatException ai)throw ai;throw new AiChatException(NETWORK_FAILURE);}
        catch(IllegalArgumentException failure){throw new AiChatException(CONTENT_TYPE_INVALID);}
    }
    private static ChatRequestException unavailable(){return new ChatRequestException(503,"CHAT_PROVIDER_NOT_READY","Dịch vụ tư vấn hoặc hạn mức chưa sẵn sàng; tin nhắn chưa được gửi.");}
}
