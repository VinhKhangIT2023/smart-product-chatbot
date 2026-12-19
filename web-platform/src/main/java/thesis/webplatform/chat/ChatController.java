package thesis.webplatform.chat;

import jakarta.servlet.http.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.config.ApiResponses;

@Controller
public class ChatController {
    static final int MAX_BODY=32768;
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private final ConversationService conversations;
    private final ChatCoordinator coordinator;
    private final ChatReadService reads;
    private final ProductFeedbackService feedback;
    private final JdbcTemplate jdbc;
    private final boolean enabled;
    public ChatController(ConversationService conversations,ChatCoordinator coordinator,ChatReadService reads,ProductFeedbackService feedback,JdbcTemplate jdbc,@Value("${thesis.chat.enabled:false}") boolean enabled){this.conversations=conversations;this.coordinator=coordinator;this.reads=reads;this.feedback=feedback;this.jdbc=jdbc;this.enabled=enabled;}
    @GetMapping("/chat")
    public String page(@AuthenticationPrincipal AccountPrincipal account,Model model,HttpServletResponse response,HttpServletRequest request,
                       @RequestParam(name="conversation_id",required=false) String conversation,
                       @RequestParam(name="history_page",required=false) String historyPage) {
        response.setHeader("Cache-Control","no-store");model.addAttribute("isMember",account!=null);
        response.setHeader("Referrer-Policy","no-referrer");
        if(account!=null&&conversation!=null&&conversation.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            // Return metadata only. This never authorizes, creates, reads or resumes a conversation.
            var session=request.getSession();String owner=account.id()+":"+account.securityRevision();
            synchronized(session) {
                var previous=session.getAttribute(HistoryNavigation.class.getName());
                HistoryNavigation navigation=previous instanceof HistoryNavigation saved&&saved.owner().equals(owner)?saved:new HistoryNavigation(owner,new LinkedHashMap<>());
                if(historyPage!=null&&historyPage.matches("[0-9]{1,7}")&&Integer.parseInt(historyPage)<=1000000) {
                    if(navigation.pages().size()>=32&&!navigation.pages().containsKey(conversation))navigation.pages().remove(navigation.pages().keySet().iterator().next());
                    navigation.pages().put(conversation,Integer.parseInt(historyPage));
                }
                session.setAttribute(HistoryNavigation.class.getName(),navigation);
                model.addAttribute("historyPage",navigation.pages().get(conversation));
            }
        }
        model.addAttribute("chatAvailable",enabled&&"AVAILABLE".equals(jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class)));return "chat/chat";
    }
    private record HistoryNavigation(String owner,LinkedHashMap<String,Integer> pages) {}
    @PostMapping("/api/chat/conversations") @ResponseBody
    public ResponseEntity<Map<String,Object>> create(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request) {
        empty(request);var result=conversations.create(ChatOwner.from(account,request,true));return response(201,result,null);
    }
    @PostMapping("/api/chat/conversations/{conversation}/restart") @ResponseBody
    public ResponseEntity<Map<String,Object>> restart(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String conversation,HttpServletRequest request) {
        empty(request);return response(200,conversations.restart(ChatOwner.from(account,request,false),conversation),null);
    }
    @PostMapping("/api/chat/conversations/{conversation}/turns") @ResponseBody
    public ResponseEntity<Map<String,Object>> submit(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String conversation,HttpServletRequest request) {
        var owner=ChatOwner.from(account,request,false);var input=ChatInput.from(body(request));var accepted=coordinator.submit(owner,conversation,input);
        var result=reads.read(owner,conversation,input.clientTurnId());return response("PROCESSING".equals(result.status())?202:200,result,accepted.request_id());
    }
    @GetMapping("/api/chat/conversations/{conversation}/turns/{client}") @ResponseBody
    public ResponseEntity<Map<String,Object>> turn(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String conversation,@PathVariable String client,HttpServletRequest request) {
        var result=reads.read(ChatOwner.from(account,request,false),conversation,client);return response(200,result,result.request_id());
    }
    @GetMapping("/api/chat/conversations/{conversation}/turns") @ResponseBody
    public ResponseEntity<Map<String,Object>> list(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String conversation,@RequestParam Map<String,String> query,HttpServletRequest request) {
        if(!Set.of("after_turn_no","limit").containsAll(query.keySet()))throw ChatReadService.invalid();
        long after=number(query.getOrDefault("after_turn_no","0")),limit=number(query.getOrDefault("limit","20"));
        if(limit>50)throw ChatReadService.invalid();return response(200,reads.list(ChatOwner.from(account,request,false),conversation,after,(int)limit),null);
    }
    @PutMapping("/api/chat/conversations/{conversation}/turns/{client}/feedback/{product}") @ResponseBody
    public ResponseEntity<Map<String,Object>> feedback(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String conversation,@PathVariable String client,@PathVariable String product,HttpServletRequest request) {
        var owner=ChatOwner.from(account,request,false);var input=body(request);
        if(input==null||!input.isObject()||input.size()!=1||!input.path("suitable").isBoolean())throw new ChatRequestException(422,"INVALID_FEEDBACK","Chỉ chọn phù hợp hoặc không phù hợp.");
        return response(200,feedback.save(owner,conversation,client,product,input.path("suitable").booleanValue()),null);
    }
    private static long number(String value){try{if(!value.matches("[0-9]{1,19}"))throw ChatReadService.invalid();return Long.parseLong(value);}catch(NumberFormatException e){throw ChatReadService.invalid();}}
    private static void empty(HttpServletRequest request) {
        try{if(request.getInputStream().read()!=-1)throw new ChatRequestException(422,"INVALID_CHAT_INPUT","Thao tác này không nhận nội dung bổ sung.");}
        catch(java.io.IOException e){throw new ChatRequestException(422,"INVALID_CHAT_INPUT","Chưa đọc được yêu cầu.");}
    }
    static JsonNode body(HttpServletRequest request) {
        try {var type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());
            if(!"application".equals(type.getType())||!"json".equals(type.getSubtype())||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset()))throw new IllegalArgumentException();
        }catch(IllegalArgumentException e){throw new ChatRequestException(415,"CHAT_CONTENT_TYPE_INVALID","Cần gửi tin nhắn dạng JSON UTF-8.");}
        try {byte[] bytes=request.getInputStream().readNBytes(MAX_BODY+1);if(bytes.length>MAX_BODY)throw new ChatRequestException(413,"CHAT_REQUEST_TOO_LARGE","Yêu cầu vượt giới hạn cho phép.");
            return JSON.readTree(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());
        }catch(ChatRequestException e){throw e;}catch(Exception e){throw new ChatRequestException(422,"INVALID_CHAT_INPUT","Tin nhắn hoặc JSON chưa hợp lệ.");}
    }
    private static ResponseEntity<Map<String,Object>> response(int status,Object result,String requestId){return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(requestId==null?ApiResponses.success(result):ApiResponses.success(result,requestId));}
    @ExceptionHandler({ChatRequestException.class,DataAccessException.class}) @ResponseBody
    public ResponseEntity<Map<String,Object>> error(Exception failure) {
        int status=503;String code="CHAT_UNAVAILABLE",message="Chưa thể xử lý hội thoại; vui lòng thử lại sau.";
        if(failure instanceof ChatRequestException chat){status=chat.status();code=chat.code();message=chat.getMessage();}
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponses.error(code,message));
    }
}
