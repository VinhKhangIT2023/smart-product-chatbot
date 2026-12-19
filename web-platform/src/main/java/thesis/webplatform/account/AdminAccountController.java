package thesis.webplatform.account;

import java.util.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.*;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import thesis.webplatform.config.ApiResponses;

@Controller
public class AdminAccountController {
    private final AdminAccountService accounts;
    @Value("${thesis.media.enabled:false}") private boolean mediaEnabled;
    public AdminAccountController(AdminAccountService accounts){this.accounts=accounts;}
    @GetMapping("/admin") public String admin(){return "redirect:/admin/users";}
    @GetMapping("/admin/users")
    public String list(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> params,Model model){
        var filter=filter(params);model.addAttribute("users",accounts.list(actor,filter));model.addAttribute("filter",filter);model.addAttribute("mediaEnabled",mediaEnabled);return "admin/users";
    }
    @GetMapping("/api/admin/users") @ResponseBody
    public Map<String,Object> apiList(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> params){return ApiResponses.success(accounts.list(actor,filter(params)));}
    @PostMapping("/admin/users")
    public String create(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> input){
        accounts.create(actor,input.get("email"),input.get("display_name"),input.get("temporary_password"),input.get("role"));return "redirect:/admin/users?created";
    }
    @PostMapping("/api/admin/users") @ResponseBody
    public ResponseEntity<Map<String,Object>> apiCreate(@AuthenticationPrincipal AccountPrincipal actor,@RequestBody JsonNode input){
        fields(input,Set.of("email","display_name","temporary_password","role"));
        String requestId=UUID.randomUUID().toString();
        var user=accounts.create(actor,string(input,"email"),string(input,"display_name"),string(input,"temporary_password"),string(input,"role"),requestId);
        return ResponseEntity.status(201).body(ApiResponses.success(user,requestId));
    }
    @PostMapping("/admin/users/{id}/{action:role|lock|unlock}")
    public String change(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String id,@PathVariable String action,@RequestParam Map<String,String> input){
        accounts.change(actor,id,revision(input.get("expected_security_revision")),action.toUpperCase(Locale.ROOT),input.get("role"));return "redirect:/admin/users?changed";
    }
    @PatchMapping("/api/admin/users/{id}/role") @ResponseBody
    public Map<String,Object> role(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String id,@RequestBody JsonNode input){
        fields(input,Set.of("role","expected_security_revision"));String requestId=UUID.randomUUID().toString();
        return ApiResponses.success(accounts.change(actor,id,revision(input),"ROLE",string(input,"role"),requestId),requestId);
    }
    @PostMapping("/api/admin/users/{id}/{action:lock|unlock}") @ResponseBody
    public Map<String,Object> lock(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String id,@PathVariable String action,@RequestBody JsonNode input){
        fields(input,Set.of("expected_security_revision"));String requestId=UUID.randomUUID().toString();
        return ApiResponses.success(accounts.change(actor,id,revision(input),action.toUpperCase(Locale.ROOT),null,requestId),requestId);
    }
    private static void fields(JsonNode input,Set<String> fields){
        if(input==null||!input.isObject()||input.size()!=fields.size())throw AdminAccountService.invalid();
        for(String field:fields)if(!input.has(field))throw AdminAccountService.invalid();
    }
    private static String string(JsonNode input,String field){var value=input.get(field);if(value==null||!value.isString())throw AdminAccountService.invalid();return value.asString();}
    private static long revision(JsonNode input){var value=input.get("expected_security_revision");if(value==null||!value.isIntegralNumber()||!value.canConvertToLong()||value.asLong()<0)throw AdminAccountService.invalid();return value.asLong();}
    private static long revision(String value){try{if(value==null||!value.matches("[0-9]{1,19}"))throw AdminAccountService.invalid();return Long.parseLong(value);}catch(NumberFormatException e){throw AdminAccountService.invalid();}}
    private static Boolean bool(String value){if(value==null||value.isEmpty())return null;if(value.equals("true"))return true;if(value.equals("false"))return false;throw AdminAccountService.invalid();}
    private static AdminAccountService.Filter filter(Map<String,String> input){
        try{return new AdminAccountService.Filter(input.get("keyword"),blank(input.get("role")),bool(input.get("locked")),bool(input.get("verified")),Integer.parseInt(input.getOrDefault("page","0")),Integer.parseInt(input.getOrDefault("size","20")));}
        catch(NumberFormatException e){throw AdminAccountService.invalid();}
    }
    private static String blank(String value){return value==null||value.isEmpty()?null:value;}
    @ExceptionHandler({AdminAccountException.class,AccountInputException.class,DataAccessException.class,HttpMessageNotReadableException.class})
    public Object error(Exception error,HttpServletRequest request,Model model){
        int status=503;String code="ACCOUNT_SERVICE_UNAVAILABLE",message="Chưa thể xử lý tài khoản lúc này. Vui lòng thử lại sau.";
        if(error instanceof AdminAccountException e){status=e.status();code=e.code();message=e.getMessage();}
        else if(error instanceof AccountInputException||error instanceof HttpMessageNotReadableException){status=422;code="INVALID_ACCOUNT_INPUT";message="Thông tin tài khoản chưa hợp lệ. Kiểm email, tên, vai trò và mật khẩu8–128ký tự.";}
        else if(error instanceof DataIntegrityViolationException){status=409;code="ACCOUNT_CONFLICT";message="Thông tin tài khoản đã thay đổi hoặc trùng. Vui lòng tải lại danh sách.";}
        if(ApiResponses.isApi(request))return ResponseEntity.status(status).body(ApiResponses.error(code,message));
        model.addAttribute("status",status);model.addAttribute("message",message);
        return new org.springframework.web.servlet.ModelAndView("admin/error",model.asMap(),HttpStatus.valueOf(status));
    }
}
