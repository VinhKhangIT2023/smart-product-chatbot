package thesis.webplatform.purchase;

import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.checkout.CheckoutInput;
import thesis.webplatform.checkout.CheckoutRequestException;
import thesis.webplatform.config.ApiResponses;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

/** Bounded RAM presentation state. Never a source of prices, ownership or business receipts. */
@RestController
public class PurchaseUiController {
    private static final String KEY=PurchaseUiController.class.getName();
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    public record State(String scope,long revision,Map<String,JsonNode> entries) {
        @Override public String toString(){return "PurchaseState[redacted]";}
    }
    private static final class Tab { long revision;final Map<String,JsonNode> entries=new LinkedHashMap<>(); }
    private static final class Store {
        String owner;final String scope=UUID.randomUUID().toString();final Map<String,Tab> tabs=new LinkedHashMap<>();
        Store(String owner){this.owner=owner;}
    }
    private static String owner(AccountPrincipal p){return p==null?"guest":"member:"+p.id()+":"+p.securityRevision();}
    private static String identity(AccountPrincipal p,HttpServletRequest request){return owner(p)+(p==null?":cart:"+Objects.toString(thesis.webplatform.cart.CartCookie.readHash(request),"none"):"");}
    private static void current(HttpSession session,AccountPrincipal p){
        var value=session.getAttribute(org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        if(value instanceof org.springframework.security.core.context.SecurityContext context&&context.getAuthentication()!=null
            &&context.getAuthentication().getPrincipal() instanceof AccountPrincipal actual&&!owner(actual).equals(owner(p)))throw changed();
    }
    private static Tab tab(Store store,String id){
        uuid(id);
        if(!store.tabs.containsKey(id)&&store.tabs.size()>=8)throw failure(409,"PURCHASE_UI_LIMIT","Đã mở nhiều tab mua hàng. Kiểm các tab đang dùng trước khi tiếp tục.");
        return store.tabs.computeIfAbsent(id,k->new Tab());
    }
    @GetMapping("/api/purchase/ui-state")
    public ResponseEntity<Map<String,Object>> get(@AuthenticationPrincipal AccountPrincipal p,@RequestParam String tab,HttpServletRequest request){
        var session=request.getSession();synchronized(session){current(session,p);var value=session.getAttribute(KEY);
            if(p==null&&value instanceof Store initial&&initial.owner.equals("guest:cart:none"))initial.owner=identity(p,request);
            Store store=value instanceof Store old&&old.owner.equals(identity(p,request))?old:new Store(identity(p,request));session.setAttribute(KEY,store);
            return ok(store,tab(store,tab));}
    }
    @PutMapping("/api/purchase/ui-state")
    public ResponseEntity<Map<String,Object>> put(@AuthenticationPrincipal AccountPrincipal p,@RequestParam String tab,HttpServletRequest request){
        JsonNode input;
        try{var type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());
            if(!"application".equals(type.getType())||!"json".equals(type.getSubtype())||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset()))throw invalid();
            byte[] bytes=request.getInputStream().readNBytes(65537);if(bytes.length>65536)throw invalid();input=JSON.readTree(bytes);
        }catch(CheckoutRequestException e){throw e;}catch(Exception e){throw invalid();}
        shape(input,Set.of("scope","revision","slot","value"));
        if(!input.path("scope").isString()||!input.path("revision").isIntegralNumber()||!input.path("revision").canConvertToLong()||!input.path("slot").isString())throw invalid();
        String slot=input.path("slot").asString();var value=input.path("value");validate(slot,value,p);
        var session=request.getSession(false);if(session==null)throw changed();
        synchronized(session){current(session,p);var old=session.getAttribute(KEY);
            if(!(old instanceof Store store)||!store.owner.equals(identity(p,request)))throw changed();var state=tab(store,tab);
            if(!store.scope.equals(input.path("scope").asString())||state.revision!=input.path("revision").longValue())throw changed();
            if(!state.entries.containsKey(slot)&&state.entries.size()>=35)throw failure(409,"PURCHASE_UI_LIMIT","Có nhiều thao tác đang giữ. Đối chiếu các yêu cầu cũ trước khi tiếp tục.");
            if(state.revision>=Integer.MAX_VALUE)throw failure(409,"PURCHASE_UI_LIMIT","Phiên đã đạt giới hạn cập nhật. Đối chiếu yêu cầu trước khi mở phiên mới.");
            state.entries.put(slot,value.deepCopy());state.revision++;return ok(store,state);}
    }
    private static void validate(String slot,JsonNode v,AccountPrincipal p){
        if("cart".equals(slot)){
            shape(v,Set.of("drafts"));var drafts=v.path("drafts");if(!drafts.isObject()||drafts.size()>100)throw invalid();
            for(var entry:drafts.properties()){text(entry.getKey(),200);shape(entry.getValue(),Set.of("quantity","base","version"));for(String key:List.of("quantity","base","version"))text(entry.getValue().path(key),40);}
        }else if("add".equals(slot)){
            shape(v,Set.of("key","product","done"));text(v.path("product"),200);if(!v.path("key").isString()||!v.path("done").isBoolean())throw invalid();uuid(v.path("key").asString());
        }else if("checkout".equals(slot)){
            if(p==null)throw failure(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");
            shape(v,Set.of("recipient","quote","attempt","created"));var recipient=v.path("recipient");shape(recipient,Set.of("name","phone","address"));
            text(recipient.path("name"),120);text(recipient.path("phone"),32);text(recipient.path("address"),1000);
            if(!v.path("quote").isNull())shape(v.path("quote"),Set.of("quote_id","cart_version","generation_id","items","total_vnd","valid_until","warnings"));
            if(!v.path("created").isNull())shape(v.path("created"),Set.of("order_id","amount_vnd","expires_at","payment_state","fulfillment_state","payment_url"));
            if(!v.path("attempt").isNull()){
                text(v.path("attempt"),8192);
                try{CheckoutInput.from(JSON.readTree(v.path("attempt").asString()));}catch(RuntimeException e){throw invalid();}
            }
        }else if(slot.startsWith("readd:")){
            if(p==null)throw failure(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");uuid(slot.substring(6));shape(v,Set.of("key","done"));
            if(!v.path("key").isString()||!v.path("done").isBoolean())throw invalid();uuid(v.path("key").asString());
        }else throw invalid();
    }
    private static void shape(JsonNode n,Set<String> keys){if(n==null||!n.isObject()||n.size()!=keys.size()||n.properties().stream().anyMatch(e->!keys.contains(e.getKey())))throw invalid();}
    private static void text(JsonNode n,int max){if(!n.isString())throw invalid();text(n.asString(),max);}
    private static void text(String s,int max){
        if(s.codePointCount(0,s.length())>max||s.chars().anyMatch(c->Character.isISOControl(c)&&c!='\n'&&c!='\r'))throw invalid();
        for(int i=0;i<s.length();i++){char c=s.charAt(i);if(Character.isLowSurrogate(c)||Character.isHighSurrogate(c)&&(++i>=s.length()||!Character.isLowSurrogate(s.charAt(i))))throw invalid();}
    }
    private static void uuid(String s){try{if(!UUID.fromString(s).toString().equals(s))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    private static ResponseEntity<Map<String,Object>> ok(Store s,Tab t){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Referrer-Policy","no-referrer").body(ApiResponses.success(new State(s.scope,t.revision,Map.copyOf(t.entries))));}
    private static CheckoutRequestException changed(){return failure(409,"PURCHASE_UI_CHANGED","Phiên hoặc trạng thái mua hàng đã đổi. Tải lại để đối chiếu; chưa tự gửi lại thao tác.");}
    private static CheckoutRequestException invalid(){return failure(422,"INVALID_PURCHASE_UI","Chưa giữ được bản nhập mua hàng. Kiểm độ dài thông tin và thử lại; chưa chuyển trang.");}
    private static CheckoutRequestException failure(int status,String code,String message){return new CheckoutRequestException(status,code,message);}
    @ExceptionHandler(CheckoutRequestException.class) public ResponseEntity<Map<String,Object>> error(CheckoutRequestException e){return ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore()).body(ApiResponses.error(e.code(),e.getMessage()));}
}
