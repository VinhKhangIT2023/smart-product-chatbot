package thesis.webplatform.chat;

import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.AccountPrincipal;

@Controller
public class ConversationHistoryController {
    private final ConversationHistoryService history;
    public ConversationHistoryController(ConversationHistoryService history){this.history=history;}
    @GetMapping("/account/conversations")
    public String list(@AuthenticationPrincipal AccountPrincipal account,@RequestParam Map<String,String> query,Model model,HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        response.setHeader("Referrer-Policy","no-referrer");
        try {
            if(!java.util.Set.of("page").containsAll(query.keySet()))throw ChatReadService.invalid();
            String value=query.getOrDefault("page","0");if(!value.matches("[0-9]{1,7}"))throw ChatReadService.invalid();
            var page=history.list(account==null?null:new ChatOwner(account,null),Integer.parseInt(value));
            model.addAttribute("history",page);
            var dates=new java.util.HashMap<String,String>();
            var format=java.time.format.DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy");
            for(var item:page.items())dates.put(item.conversation_id(),item.created_at().atOffset(java.time.ZoneOffset.UTC).atZoneSameInstant(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).format(format));
            model.addAttribute("historyDates",dates);
        }catch(ChatRequestException e){response.setStatus(e.status());model.addAttribute("errorMessage",e.getMessage());}
        catch(DataAccessException e){response.setStatus(503);model.addAttribute("errorMessage","Chưa thể đọc lịch sử; vui lòng thử lại sau.");}
        return "chat/history";
    }
}
