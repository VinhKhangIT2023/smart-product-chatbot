package thesis.webplatform.chat;

import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.config.ApiResponses;

/** Ephemeral presentation state. No SQL writes, AI dispatch or browser content storage. */
@RestController
public class ChatUiController {
    private static final String KEY=ChatUiController.class.getName();
    private final ConversationService conversations;
    public ChatUiController(ConversationService conversations) { this.conversations=conversations; }
    public record Entry(String draft,String pending_id) {
        @Override public String toString() { return "Entry[redacted]"; }
    }
    public record State(String scope,long revision,String active_conversation_id,Map<String,Entry> entries) {
        @Override public String toString() { return "State[redacted]"; }
    }
    private static final class Tab {
        long revision;
        String active;
        final LinkedHashMap<String,Entry> entries=new LinkedHashMap<>();
    }
    private static final class Store {
        final String owner,scope=UUID.randomUUID().toString();
        final Map<String,Tab> tabs=new LinkedHashMap<>();
        Store(String owner) { this.owner=owner; }
    }
    private static Store store(HttpSession session,AccountPrincipal account) {
        String owner=owner(account);
        var value=session.getAttribute(KEY);
        if(!(value instanceof Store existing)||!existing.owner.equals(owner)) {
            var fresh=new Store(owner);session.setAttribute(KEY,fresh);return fresh;
        }
        return (Store)value;
    }
    private static String owner(AccountPrincipal account) {return account==null?"guest":"member:"+account.id()+":"+account.securityRevision();}
    private static void currentSessionOwner(HttpSession session,AccountPrincipal account) {
        var context=session.getAttribute(org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        if(context instanceof org.springframework.security.core.context.SecurityContext security
                &&security.getAuthentication()!=null&&security.getAuthentication().getPrincipal() instanceof AccountPrincipal current
                &&!owner(current).equals(owner(account)))throw failure(409,"CHAT_UI_CHANGED","Tài khoản đã đổi. Tải lại trước khi tiếp tục.");
    }
    private static Tab tab(Store store,String id) {
        uuid(id);
        if(!store.tabs.containsKey(id)&&store.tabs.size()>=8)throw failure(409,"CHAT_UI_LIMIT","Đã mở nhiều tab tư vấn. Đóng phiên rồi đăng nhập lại nếu cần; nội dung đã lưu vẫn còn.");
        return store.tabs.computeIfAbsent(id,key->new Tab());
    }
    private static State view(Store store,Tab tab) {
        return new State(store.scope,tab.revision,tab.active,Collections.unmodifiableMap(new LinkedHashMap<>(tab.entries)));
    }
    @GetMapping("/api/chat/ui-state")
    public ResponseEntity<Map<String,Object>> get(@AuthenticationPrincipal AccountPrincipal account,@RequestParam String tab,HttpServletRequest request) {
        var session=request.getSession();
        synchronized(session) { currentSessionOwner(session,account);var store=store(session,account);return ok(view(store,tab(store,tab))); }
    }
    @PutMapping("/api/chat/ui-state")
    public ResponseEntity<Map<String,Object>> put(@AuthenticationPrincipal AccountPrincipal account,@RequestParam String tab,HttpServletRequest request) {
        var input=ChatController.body(request);
        if(input==null||!input.isObject()||input.size()!=7||!input.has("scope")||!input.path("scope").isString()
                ||!input.has("revision")||!input.path("revision").isIntegralNumber()||!input.path("revision").canConvertToLong()
                ||!input.path("conversation_id").isString()||!input.path("draft").isString()
                ||!input.path("pending_id").isString()||!input.path("active").isBoolean()||!input.path("clear").isBoolean())throw invalid();
        String id=input.path("conversation_id").asString(),draft=input.path("draft").asString(),pending=input.path("pending_id").asString();
        if(!id.isEmpty())uuid(id);if(!pending.isEmpty())uuid(pending);
        if(id.isEmpty()&&!pending.isEmpty()||draft.codePointCount(0,draft.length())>2000||draft.indexOf('\0')>=0)throw invalid();
        for(int i=0;i<draft.length();i++) {
            char c=draft.charAt(i);
            if(Character.isLowSurrogate(c)||Character.isHighSurrogate(c)&&(++i>=draft.length()||!Character.isLowSurrogate(draft.charAt(i))))throw invalid();
        }
        var session=request.getSession(false);if(session==null)throw failure(409,"CHAT_UI_CHANGED","Phiên đã đổi. Tải lại trước khi tiếp tục.");
        synchronized(session) {
            currentSessionOwner(session,account);
            // A late write from a former owner must neither reset nor overwrite the new owner's state.
            var existing=session.getAttribute(KEY);
            if(!(existing instanceof Store store)||!store.owner.equals(owner(account)))throw failure(409,"CHAT_UI_CHANGED","Phiên đã đổi. Tải lại trước khi tiếp tục.");
            var state=tab(store,tab);
            if(!store.scope.equals(input.path("scope").asString())||state.revision!=input.path("revision").longValue())
                throw failure(409,"CHAT_UI_CHANGED","Trạng thái tư vấn đã đổi. Tải lại để kiểm tra; không tự gửi lại tin.");
            if(!id.isEmpty())conversations.read(ChatOwner.from(account,request,false),id);
            String key=id.isEmpty()?"new":id;
            if(!state.entries.containsKey(key)&&state.entries.size()>=8) {
                String removable=state.entries.entrySet().stream().filter(e->e.getValue().draft().isEmpty()&&e.getValue().pending_id().isEmpty()&&!e.getKey().equals(state.active)).map(Map.Entry::getKey).findFirst().orElseThrow(()->failure(409,"CHAT_UI_LIMIT","Có nhiều cuộc còn bản nháp hoặc lượt chờ. Kiểm tra các cuộc đó trước khi mở thêm."));
                state.entries.remove(removable);
            }
            if(input.path("clear").booleanValue())state.entries.remove(key);
            else state.entries.put(key,new Entry(draft,pending));
            if(input.path("active").booleanValue())state.active=id.isEmpty()?null:id;
            state.revision++;return ok(view(store,state));
        }
    }
    private static void uuid(String id) { try { if(id==null||!UUID.fromString(id).toString().equals(id))throw invalid(); }catch(IllegalArgumentException e){throw invalid();} }
    private static ChatRequestException invalid() { return failure(422,"INVALID_CHAT_UI","Trạng thái tư vấn chưa hợp lệ; bản nháp tối đa 2.000 ký tự."); }
    private static ChatRequestException failure(int status,String code,String message) {return new ChatRequestException(status,code,message);}
    private static ResponseEntity<Map<String,Object>> ok(State state) {return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(state));}
    @ExceptionHandler(ChatRequestException.class)
    public ResponseEntity<Map<String,Object>> error(ChatRequestException e) {return ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore()).body(ApiResponses.error(e.code(),e.getMessage()));}
    @ExceptionHandler(org.springframework.dao.DataAccessException.class)
    public ResponseEntity<Map<String,Object>> unavailable() {return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(ApiResponses.error("CHAT_UI_UNAVAILABLE","Chưa kiểm tra được cuộc tư vấn. Bản nháp đã giữ vẫn còn trong phiên."));}
}
