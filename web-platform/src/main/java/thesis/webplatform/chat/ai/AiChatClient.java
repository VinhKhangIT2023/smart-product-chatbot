package thesis.webplatform.chat.ai;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.chat.ChatInput;
import static thesis.webplatform.chat.ai.AiChatException.Code.*;

/** Target protocol adapter, constructed by runtime configuration only when chat is explicitly enabled. */
public final class AiChatClient {
    public static final int MAX_RESPONSE=1024*1024;
    // Bound subsequent SQL snapshot work; this is an admission limit, not the scientific Top-K.
    public static final int MAX_RECOMMENDATIONS=100;
    public enum PricingMode { USD_DERIVED, FIXED_VND }
    public enum Action { ASK_HARD_SLOT, ASK_SOFT_SLOT, SEARCH_PRODUCTS, END_SESSION, PRODUCT_DETAILS,
        CLARIFY_PRODUCT, CLARIFY_CATEGORY, CLARIFY_COLOR, CLARIFY_MATERIAL, CLARIFY_NEED, CATALOG_EXHAUSTED, RETRY }
    public record Request(ChatInput input,String sessionId,String catalogVersion,String fxSnapshotId,Set<PricingMode> allowedPricingModes){
        public Request {
            if(input==null||sessionId!=null&&!opaqueId(sessionId)||!uuid(catalogVersion)||fxSnapshotId!=null&&!uuid(fxSnapshotId)
                    ||allowedPricingModes==null||allowedPricingModes.isEmpty()||allowedPricingModes.stream().anyMatch(Objects::isNull)
                    ||fxSnapshotId==null&&allowedPricingModes.contains(PricingMode.USD_DERIVED))throw new AiChatException(REQUEST_INVALID);
            allowedPricingModes=Set.copyOf(allowedPricingModes);
        }
        @Override public String toString(){return "AiChatRequest[redacted]";}
    }
    public record Recommendation(String productId,String matchType,String nearReason,BigDecimal similarityScore){
        @Override public String toString(){return "AiRecommendation[redacted]";}
    }
    public record Result(String sessionId,String reply,Action action,JsonNode slots,List<Recommendation> recommendations,
                         String catalogVersion,String fxSnapshotId,boolean sourceErrorMarker){
        public Result {slots=slots.deepCopy();recommendations=List.copyOf(recommendations);}
        @Override public JsonNode slots(){return slots.deepCopy();}
        @Override public String toString(){return "AiChatResult[redacted]";}
        public boolean contextChanged(Request request){return request.sessionId()!=null&&!request.sessionId().equals(sessionId);}
    }
    private static final Set<String> SLOT_KEYS=Set.of("category","size_space","price_range","color","material","style","brand","free_text","product_size_text");
    private static final String SOURCE_NO_CONFIG="[Chưa cấu hình QWEN_API_KEY trong .env nên chưa sinh được phản hồi tự nhiên.]";
    private static final String SOURCE_EMPTY="Xin lỗi, hệ thống tư vấn đang bận xử lý, bạn vui lòng nhắn lại câu hỏi hoặc thử lại sau giây lát nhé.";
    private static final String SAFE_REPORTED_ERROR="Dịch vụ tư vấn chưa trả được lời phản hồi. Lượt này không được tự gửi lại; vui lòng bắt đầu phiên tư vấn mới.";
    private final URI base;
    private final String authName,authValue;
    private final HttpClient client;
    private final Duration requestTimeout,wholeTimeout;
    private final JsonMapper json=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();

    public AiChatClient(String base,String authName,String authValue){
        this(base,authName,authValue,HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(),Duration.ofSeconds(90),Duration.ofSeconds(95));
    }
    AiChatClient(String base,String name,String value,HttpClient client,Duration requestTimeout,Duration wholeTimeout){
        try{
            this.base=URI.create(base);
            if(this.base.getHost()==null||this.base.getUserInfo()!=null||this.base.getQuery()!=null||this.base.getFragment()!=null||!Set.of("","/").contains(this.base.getPath()))throw new IllegalArgumentException();
            if(!"https".equals(this.base.getScheme())&&!("http".equals(this.base.getScheme())&&Set.of("127.0.0.1","[::1]","::1").contains(this.base.getHost())))throw new IllegalArgumentException();
            if(name==null||!name.matches("[A-Za-z][A-Za-z0-9-]{0,63}")||Set.of("host","cookie","content-length","connection","content-type","accept","expect","upgrade").contains(name.toLowerCase(Locale.ROOT))
                    ||value==null||value.isBlank()||value.length()>4096||value.chars().anyMatch(c->c<32||c>126))throw new IllegalArgumentException();
            if(client==null||client.followRedirects()!=HttpClient.Redirect.NEVER||requestTimeout==null||requestTimeout.isZero()||requestTimeout.isNegative()||wholeTimeout==null||wholeTimeout.compareTo(requestTimeout)<0)throw new IllegalArgumentException();
        }catch(IllegalArgumentException|NullPointerException e){throw new AiChatException(CONFIG_INVALID);}
        this.authName=name;this.authValue=value;this.client=client;this.requestTimeout=requestTimeout;this.wholeTimeout=wholeTimeout;
    }
    /** Read-only local budget admission; never calls the inference provider. */
    public void checkAdmission(){
        try{
            var request=HttpRequest.newBuilder(base.resolve("/chat/admission")).timeout(Duration.ofSeconds(3)).header(authName,authValue).GET().build();
            var response=client.sendAsync(request,info->new LimitedBody()).get(4,TimeUnit.SECONDS);
            if(response.statusCode()!=200)throw new IllegalStateException();
            var state=json.readTree(response.body());
            if(state.path("available").isBoolean()&&state.path("available").asBoolean())return;
            String code=state.path("code").asString();
            String message=switch(code){
                case "STANDING_DAILY_CALL_LIMIT" -> "Đã hết hạn mức gọi AI hôm nay; ngày mới bắt đầu lúc 00:00 giờ Việt Nam.";
                case "STANDING_BUDGET_EXHAUSTED" -> "Ngân sách AI còn lại không đủ cho lượt mới. Kiểm tra hạn mức ngày hoặc tổng ngân sách với người vận hành.";
                case "STANDING_PROVIDER_COOLDOWN" -> "AI đang tạm nghỉ sau các lỗi liên tiếp. Vui lòng đợi 60 giây rồi gửi lại chủ động.";
                default -> "AI chưa sẵn sàng. Vui lòng kiểm tra dịch vụ với người vận hành.";
            };
            throw new thesis.webplatform.chat.ChatRequestException(503,"CHAT_PROVIDER_NOT_READY",message+" Tin nhắn chưa được gửi.");
        }catch(thesis.webplatform.chat.ChatRequestException failure){throw failure;}
        catch(InterruptedException failure){Thread.currentThread().interrupt();throw new thesis.webplatform.chat.ChatRequestException(503,"CHAT_PROVIDER_NOT_READY","Dịch vụ AI chưa sẵn sàng; tin nhắn chưa được gửi.");}
        catch(Exception failure){throw new thesis.webplatform.chat.ChatRequestException(503,"CHAT_PROVIDER_NOT_READY","Dịch vụ AI chưa sẵn sàng; tin nhắn chưa được gửi.");}
    }
    public Result execute(Request request){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Chat HTTP must run outside database transaction.");
        if(request==null)throw new AiChatException(REQUEST_INVALID);
        var body=json.createObjectNode().put("session_id",request.sessionId()).put("message",request.input().message()).put("catalog_version",request.catalogVersion());
        var modes=body.putArray("allowed_pricing_modes");for(var mode:PricingMode.values())if(request.allowedPricingModes().contains(mode))modes.add(mode.name());
        var post=HttpRequest.newBuilder(base.resolve("/chat")).timeout(requestTimeout).header("Content-Type","application/json").header("Accept","application/json").header(authName,authValue).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        CompletableFuture<HttpResponse<byte[]>> future;
        try {future=client.sendAsync(post,info->new LimitedBody());}catch(RuntimeException e){throw new AiChatException(NETWORK_FAILURE);}
        try{
            var response=future.get(wholeTimeout.toMillis(),TimeUnit.MILLISECONDS);
            if(response.statusCode()!=200)throw new AiChatException(response.statusCode()==409?HTTP_CONFLICT:HTTP_REJECTED);
            try{var type=MediaType.parseMediaType(response.headers().firstValue("Content-Type").orElse(""));
                if(!type.getType().equals("application")||!type.getSubtype().equals("json")||type.getCharset()!=null&&!type.getCharset().equals(StandardCharsets.UTF_8))throw new AiChatException(CONTENT_TYPE_INVALID);
            }catch(IllegalArgumentException e){throw new AiChatException(CONTENT_TYPE_INVALID);}
            String text;
            try{text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(response.body())).toString();}catch(CharacterCodingException e){throw new AiChatException(UTF8_INVALID);}
            try{return result(json.readTree(text),request);}catch(AiChatException e){throw e;}catch(RuntimeException e){throw new AiChatException(RESPONSE_INVALID);}
        }catch(TimeoutException e){future.cancel(true);throw new AiChatException(TIMEOUT);}
        catch(InterruptedException e){future.cancel(true);Thread.currentThread().interrupt();throw new AiChatException(INTERRUPTED);}
        catch(ExecutionException e){future.cancel(true);if(e.getCause() instanceof AiChatException failure)throw failure;throw new AiChatException(NETWORK_FAILURE);}
    }
    private Result result(JsonNode node,Request request){
        if(node==null||!node.isObject()||!node.path("catalog_version").isString()||!node.path("catalog_version").asString().equals(request.catalogVersion())||!node.has("fx_snapshot_id"))throw new AiChatException(METADATA_MISMATCH);
        var fx=node.get("fx_snapshot_id");if(!fx.isNull()&&(!fx.isString()||!uuid(fx.asString()))||!Objects.equals(fx.isNull()?null:fx.asString(),request.fxSnapshotId()))throw new AiChatException(METADATA_MISMATCH);
        if(!node.path("session_id").isString()||!opaqueId(node.path("session_id").asString())||!node.path("reply").isString()||!validText(node.path("reply").asString())||node.path("reply").asString().isBlank()
                ||!node.path("action").isString()||!node.path("slots").isObject()||!node.path("recommended_products").isArray()
                ||node.path("recommended_products").size()>MAX_RECOMMENDATIONS)throw new AiChatException(RESPONSE_INVALID);
        Action action;try{action=Action.valueOf(node.path("action").asString());if(!Set.of(Action.ASK_HARD_SLOT,Action.ASK_SOFT_SLOT,Action.SEARCH_PRODUCTS,Action.END_SESSION).contains(action))throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw new AiChatException(RESPONSE_INVALID);}
        var slots=json.createObjectNode();for(var slot:node.path("slots").properties())if(SLOT_KEYS.contains(slot.getKey())){validateSlot(slot.getValue(),0);slots.set(slot.getKey(),slot.getValue().deepCopy());}
        var recommendations=new ArrayList<Recommendation>();
        for(var item:node.path("recommended_products")){
            if(!item.isObject()||!item.path("product_id").isString()||!item.path("product_id").asString().matches("[A-Za-z0-9_-]{1,64}"))throw new AiChatException(RESPONSE_INVALID);
            String match=optionalText(item,"match_type"),reason=optionalText(item,"near_reason");if(match!=null&&!Set.of("exact","near").contains(match))throw new AiChatException(RESPONSE_INVALID);
            var score=item.get("_similarity_score");if(score!=null&&!score.isNull()&&(!score.isNumber()||!Double.isFinite(score.decimalValue().doubleValue())))throw new AiChatException(RESPONSE_INVALID);
            recommendations.add(new Recommendation(item.path("product_id").asString(),match,reason,score==null||score.isNull()?null:score.decimalValue()));
        }
        String reply=node.path("reply").asString();boolean reported=reply.equals(SOURCE_NO_CONFIG)||reply.startsWith("[Lỗi gọi Qwen API:")||reply.equals(SOURCE_EMPTY);
        return new Result(node.path("session_id").asString(),reported?SAFE_REPORTED_ERROR:reply,action,slots,recommendations,request.catalogVersion(),request.fxSnapshotId(),reported);
    }
    private static String optionalText(JsonNode item,String field){var node=item.get(field);if(node==null||node.isNull())return null;if(!node.isString()||!validText(node.asString()))throw new AiChatException(RESPONSE_INVALID);return node.asString();}
    private static void validateSlot(JsonNode node,int depth){
        if(depth>32||node.isString()&&!validText(node.asString()))throw new AiChatException(RESPONSE_INVALID);
        if(node.isObject())for(var entry:node.properties()){if(!validText(entry.getKey()))throw new AiChatException(RESPONSE_INVALID);validateSlot(entry.getValue(),depth+1);}
        else if(node.isArray())for(var value:node)validateSlot(value,depth+1);
    }
    private static boolean uuid(String value){try{return value!=null&&UUID.fromString(value).toString().equals(value);}catch(IllegalArgumentException e){return false;}}
    private static boolean opaqueId(String value){return value!=null&&value.length()>=1&&value.length()<=128&&value.chars().allMatch(c->c>=33&&c<=126);}
    private static boolean validText(String value){
        if(value.codePointCount(0,value.length())>20000)return false;
        for(int i=0;i<value.length();i++){char c=value.charAt(i);if(c==0||Character.isLowSurrogate(c))return false;if(Character.isHighSurrogate(c)&&(i+1>=value.length()||!Character.isLowSurrogate(value.charAt(++i))))return false;}return true;
    }
    static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody(){return result;}
        public void onSubscribe(Flow.Subscription value){subscription=value;subscription.request(1);}
        public void onNext(List<ByteBuffer> buffers){
            long count=buffers.stream().mapToLong(ByteBuffer::remaining).sum();
            if(bytes.size()+count>MAX_RESPONSE){subscription.cancel();result.completeExceptionally(new AiChatException(RESPONSE_SIZE_INVALID));return;}
            for(var buffer:buffers){byte[] data=new byte[buffer.remaining()];buffer.get(data);bytes.writeBytes(data);}subscription.request(1);
        }
        public void onError(Throwable error){result.completeExceptionally(error);}
        public void onComplete(){result.complete(bytes.toByteArray());}
    }
}
