package thesis.webplatform.statistics;

import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.config.ApiResponses;

@Controller
public class StatisticsController {
    private final StatisticsService statistics;
    public StatisticsController(StatisticsService statistics){this.statistics=statistics;}
    @GetMapping("/admin/statistics")
    public String page(HttpServletResponse response){response.setHeader("Cache-Control","no-store");response.setHeader("Referrer-Policy","no-referrer");return "admin/statistics";}
    @GetMapping("/api/admin/statistics") @ResponseBody
    public ResponseEntity<Map<String,Object>> read(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request){
        var params=request.getParameterMap();
        if(!params.keySet().equals(Set.of("from","to"))||params.values().stream().anyMatch(v->v.length!=1))throw StatisticsRange.invalid();
        var range=StatisticsRange.parse(params.get("from")[0],params.get("to")[0]);
        return ResponseEntity.ok().header("Cache-Control","no-store").header("Referrer-Policy","no-referrer").body(ApiResponses.success(statistics.read(account,range)));
    }
    @ExceptionHandler(StatisticsRequestException.class) @ResponseBody
    public ResponseEntity<Map<String,Object>> invalid(StatisticsRequestException e){return ResponseEntity.status(e.status()).header("Cache-Control","no-store").body(ApiResponses.error(e.code(),e.getMessage()));}
    @ExceptionHandler(DataAccessException.class) @ResponseBody
    public ResponseEntity<Map<String,Object>> unavailable(){return ResponseEntity.status(503).header("Cache-Control","no-store").body(ApiResponses.error("STATISTICS_UNAVAILABLE","Chưa thể đọc thống kê. Vui lòng thử lại sau."));}
}
