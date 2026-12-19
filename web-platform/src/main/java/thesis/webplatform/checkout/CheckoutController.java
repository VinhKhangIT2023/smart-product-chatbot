package thesis.webplatform.checkout;

import jakarta.servlet.http.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.config.ApiResponses;

@Controller
public class CheckoutController {
    public record Result(String order_id,String amount_vnd,String expires_at,String payment_state,String fulfillment_state,String payment_url) {}
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private final CheckoutService checkout;
    private final ObjectProvider<CheckoutPaymentGateway> gateways;
    public CheckoutController(CheckoutService checkout,ObjectProvider<CheckoutPaymentGateway> gateways){this.checkout=checkout;this.gateways=gateways;}
    @GetMapping("/checkout") public String page(HttpServletResponse response){response.setHeader("Cache-Control","no-store");response.setHeader("Referrer-Policy","no-referrer");return "checkout/checkout";}
    @PostMapping("/api/checkouts/preview") @ResponseBody
    public ResponseEntity<Map<String,Object>> preview(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request){return success(checkout.preview(account,CheckoutInput.preview(body(request,4096))));}
    @PostMapping("/api/checkouts") @ResponseBody
    public ResponseEntity<Map<String,Object>> create(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request){
        var input=CheckoutInput.from(body(request,16384));var old=checkout.replay(account,input);var gateway=gateways.getIfAvailable();
        if(old.isEmpty()){
            if(gateway==null)throw new CheckoutRequestException(503,"PAYMENT_NOT_CONFIGURED","Thanh toán sandbox đang được chuẩn bị; chưa tạo đơn hoặc giữ hàng.");
            gateway.requireConfigured();
        }
        var order=old.orElseGet(()->checkout.checkout(account,input));
        // URL generation is after the checkout commit. Retry reads the same order, never holds again.
        String url=gateway!=null&&"PENDING".equals(order.payment_state())?gateway.paymentUrl(order,request.getRemoteAddr()):null;
        order=checkout.view(account,order.order_id());
        if(!"PENDING".equals(order.payment_state()))url=null;
        return success(new Result(order.order_id(),order.amount_vnd(),order.expires_at(),order.payment_state(),order.fulfillment_state(),url));
    }
    private static JsonNode body(HttpServletRequest request,int maximum){
        if(!request.getParameterMap().isEmpty())throw invalid();
        try{var type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());if(!"application".equals(type.getType())||!"json".equals(type.getSubtype())||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset()))throw new IllegalArgumentException();}
        catch(IllegalArgumentException e){throw new CheckoutRequestException(415,"CHECKOUT_CONTENT_TYPE_INVALID","Cần gửi JSON UTF-8.");}
        try{var bytes=request.getInputStream().readNBytes(maximum+1);if(bytes.length>maximum)throw new CheckoutRequestException(413,"CHECKOUT_REQUEST_TOO_LARGE","Yêu cầu vượt giới hạn cho phép.");return JSON.readTree(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());}
        catch(CheckoutRequestException e){throw e;}catch(Exception e){throw invalid();}
    }
    private static CheckoutRequestException invalid(){return new CheckoutRequestException(422,"INVALID_CHECKOUT_INPUT","Cần gửi đúng các thông tin xác nhận đơn.");}
    private static ResponseEntity<Map<String,Object>> success(Object value){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(value));}
    @ExceptionHandler({CheckoutRequestException.class,DataAccessException.class,IllegalStateException.class}) @ResponseBody
    public ResponseEntity<Map<String,Object>> error(Exception failure){int status=503;String code="CHECKOUT_UNAVAILABLE",message="Chưa thể xử lý đơn. Chưa báo lưu thành công; kiểm lại với cùng mã xác nhận.";if(failure instanceof CheckoutRequestException e){status=e.status();code=e.code();message=e.getMessage();}return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponses.error(code,message));}
}
