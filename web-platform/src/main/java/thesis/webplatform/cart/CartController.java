package thesis.webplatform.cart;

import jakarta.servlet.http.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.config.ApiResponses;

@Controller
public class CartController {
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private final CartService carts;
    public CartController(CartService carts){this.carts=carts;}
    @GetMapping("/cart")
    public String page(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request,HttpServletResponse response,Model model){
        response.setHeader("Cache-Control","no-store");var session=request.getSession(false);
        response.setHeader("Referrer-Policy","no-referrer");
        if(session!=null&&session.getAttribute(CartLoginSuccessHandler.NOTICE) instanceof CartLoginSuccessHandler.MergeNotice notice&&account!=null&&notice.owner()==account.id()){
            model.addAttribute("mergeNotice",notice.message());model.addAttribute("mergePending",notice.pending());
        }
        return "cart/cart";
    }
    @GetMapping("/api/cart") @ResponseBody
    public ResponseEntity<Map<String,Object>> get(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request,HttpServletResponse response){
        if(!request.getParameterMap().isEmpty())throw CartInput.invalid();
        if(account!=null)return success(carts.view(new CartOwner(account,null)));
        String hash=CartCookie.readHash(request);
        if(hash!=null){try{var result=carts.view(new CartOwner(null,hash));CartCookie.renew(request,response);return success(result);}catch(CartRequestException e){if(!"GUEST_CART_EXPIRED".equals(e.code()))throw e;}}
        return success(carts.createGuest(CartCookie.issue(request,response)));
    }
    @PostMapping("/api/cart/items") @ResponseBody
    public ResponseEntity<Map<String,Object>> add(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request,HttpServletResponse response){var result=carts.add(owner(account,request),CartInput.add(body(request)));renew(account,request,response);return success(result);}
    @PatchMapping("/api/cart/items/{product}") @ResponseBody
    public ResponseEntity<Map<String,Object>> set(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String product,HttpServletRequest request,HttpServletResponse response){var result=carts.set(owner(account,request),product,CartInput.set(body(request)));renew(account,request,response);return success(result);}
    @DeleteMapping("/api/cart/items/{product}") @ResponseBody
    public ResponseEntity<Map<String,Object>> remove(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String product,HttpServletRequest request,HttpServletResponse response){var result=carts.remove(owner(account,request),product,CartInput.remove(body(request)));renew(account,request,response);return success(result);}
    private static CartOwner owner(AccountPrincipal account,HttpServletRequest request){if(account!=null)return new CartOwner(account,null);String hash=CartCookie.readHash(request);if(hash==null)throw CartService.expired();return new CartOwner(null,hash);}
    private static void renew(AccountPrincipal account,HttpServletRequest request,HttpServletResponse response){if(account==null)CartCookie.renew(request,response);}
    private static JsonNode body(HttpServletRequest request){
        if(!request.getParameterMap().isEmpty())throw CartInput.invalid();
        try{var type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());if(!"application".equals(type.getType())||!"json".equals(type.getSubtype())||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset()))throw new IllegalArgumentException();}
        catch(IllegalArgumentException e){throw new CartRequestException(415,"CART_CONTENT_TYPE_INVALID","Cần gửi JSON UTF-8.");}
        try{var bytes=request.getInputStream().readNBytes(4097);if(bytes.length>4096)throw new CartRequestException(413,"CART_REQUEST_TOO_LARGE","Yêu cầu vượt giới hạn cho phép.");return JSON.readTree(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());}
        catch(CartRequestException e){throw e;}catch(Exception e){throw CartInput.invalid();}
    }
    private static ResponseEntity<Map<String,Object>> success(Object value){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(value));}
    @ExceptionHandler({CartRequestException.class,DataAccessException.class}) @ResponseBody
    public ResponseEntity<Map<String,Object>> error(Exception failure){int status=503;String code="CART_UNAVAILABLE",message="Chưa thể xử lý giỏ. Dữ liệu chưa được báo lưu thành công; vui lòng thử lại sau.";if(failure instanceof CartRequestException e){status=e.status();code=e.code();message=e.getMessage();}return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponses.error(code,message));}
}
