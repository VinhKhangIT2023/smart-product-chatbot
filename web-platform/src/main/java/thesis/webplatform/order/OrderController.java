package thesis.webplatform.order;

import jakarta.servlet.http.*;
import java.math.BigInteger;
import java.nio.*;
import java.nio.charset.*;
import java.text.NumberFormat;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.cart.*;
import thesis.webplatform.checkout.*;
import thesis.webplatform.config.ApiResponses;

@Controller
public class OrderController {
    public record Result(OrderService.Detail order,String payment_url) {}
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private final OrderService orders;
    private final CartService carts;
    private final ObjectProvider<CheckoutPaymentGateway> gateways;
    public OrderController(OrderService orders,CartService carts,ObjectProvider<CheckoutPaymentGateway> gateways){this.orders=orders;this.carts=carts;this.gateways=gateways;}
    @GetMapping("/account/orders")
    public String listPage(HttpServletResponse response){privatePage(response);return "order/list";}
    @GetMapping("/account/orders/{id}")
    public String detailPage(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String id,HttpServletResponse response,Model model){
        privatePage(response);orders.detail(account,id);model.addAttribute("orderId",id);return "order/detail";
    }
    @GetMapping("/admin/payment-exceptions")
    public String exceptionPage(HttpServletResponse response){privatePage(response);return "order/exceptions";}
    @GetMapping("/account/orders/{id}/payment-result")
    public String paymentResultPage(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String id,HttpServletResponse response,Model model){
        privatePage(response);
        var result=orders.paymentResult(account,id);
        model.addAttribute("result",result);
        model.addAttribute("amount",NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN")).format(new BigInteger(result.amount_vnd())));
        return "payment/result";
    }
    @GetMapping("/api/orders/{id}/payment-result") @ResponseBody
    public ResponseEntity<Map<String,Object>> paymentResult(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable String id,HttpServletRequest request){
        noQuery(request);
        return success(orders.paymentResult(account,id));
    }
    @GetMapping("/api/orders") @ResponseBody
    public ResponseEntity<Map<String,Object>> list(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request){var page=page(request);return success(orders.list(account,page[0],page[1]));}
    @GetMapping("/api/orders/{id}") @ResponseBody
    public ResponseEntity<Map<String,Object>> detail(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String id,HttpServletRequest request){
        noQuery(request);var order=orders.detail(account,id);String url=null;var gateway=gateways.getIfAvailable();
        if(gateway!=null&&"PENDING".equals(order.payment_state())){
            var view=new CheckoutService.OrderView(id,order.amount_vnd(),order.expires_at(),order.payment_state(),order.fulfillment_state());
            url=gateway.paymentUrl(view,request.getRemoteAddr());
            order=orders.detail(account,id);if(!"PENDING".equals(order.payment_state()))url=null;
        }
        return success(new Result(order,url));
    }
    @PostMapping("/api/orders/{id}/cancel") @ResponseBody
    public ResponseEntity<Map<String,Object>> cancel(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String id,HttpServletRequest request){
        OrderInput.cancel(body(request));var result=orders.cancel(account,id);
        // The service transaction has committed expiry/cancel before an expected HTTP refusal.
        if(!result.accepted())throw new CheckoutRequestException(409,"ORDER_NOT_PENDING","Đơn không còn chờ thanh toán; không thể hủy. Vui lòng tải lại trạng thái.");
        var order=result.order();
        return success(new CheckoutService.OrderView(order.orderId(),order.amountVnd(),order.expiresAt(),order.paymentState(),order.fulfillmentState()));
    }
    @PostMapping("/api/orders/{id}/re-add-to-cart") @ResponseBody
    public ResponseEntity<Map<String,Object>> reAdd(@AuthenticationPrincipal AccountPrincipal account,@PathVariable String id,HttpServletRequest request){
        var key=OrderInput.reAdd(body(request));var result=carts.reAdd(account,id,key);
        if(!result.accepted())throw new CartRequestException(409,result.code(),result.message());
        return success(result);
    }
    @GetMapping("/api/admin/payment-exceptions") @ResponseBody
    public ResponseEntity<Map<String,Object>> exceptions(@AuthenticationPrincipal AccountPrincipal account,HttpServletRequest request){var page=page(request);return success(orders.exceptions(account,page[0],page[1]));}
    private static int[] page(HttpServletRequest request){
        var values=request.getParameterMap();if(!Set.of("page","size").containsAll(values.keySet()))throw OrderInput.invalid();
        int page=number(values,"page",0),size=number(values,"size",20);OrderInput.page(page,size);return new int[]{page,size};
    }
    private static int number(Map<String,String[]> values,String key,int fallback){
        var value=values.get(key);if(value==null)return fallback;
        if(value.length!=1||!value[0].matches("[0-9]{1,10}"))throw OrderInput.invalid();
        try{return Integer.parseInt(value[0]);}catch(NumberFormatException error){throw OrderInput.invalid();}
    }
    private static void noQuery(HttpServletRequest request){if(!request.getParameterMap().isEmpty())throw OrderInput.invalid();}
    private static JsonNode body(HttpServletRequest request){
        noQuery(request);
        try{var type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());if(!"application".equals(type.getType())||!"json".equals(type.getSubtype())||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset()))throw new IllegalArgumentException();}
        catch(IllegalArgumentException error){throw new CheckoutRequestException(415,"ORDER_CONTENT_TYPE_INVALID","Cần gửi JSON UTF-8.");}
        try{var bytes=request.getInputStream().readNBytes(4097);if(bytes.length>4096)throw new CheckoutRequestException(413,"ORDER_REQUEST_TOO_LARGE","Yêu cầu vượt giới hạn cho phép.");return JSON.readTree(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString());}
        catch(CheckoutRequestException error){throw error;}catch(Exception error){throw OrderInput.invalid();}
    }
    private static void privatePage(HttpServletResponse response){response.setHeader("Cache-Control","no-store");response.setHeader("Referrer-Policy","no-referrer");}
    private static ResponseEntity<Map<String,Object>> success(Object value){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Referrer-Policy","no-referrer").body(ApiResponses.success(value));}
    @ExceptionHandler({CheckoutRequestException.class,CartRequestException.class,DataAccessException.class,IllegalStateException.class})
    public Object error(Exception failure,HttpServletRequest request){
        int status=503;String code="ORDER_UNAVAILABLE",message="Chưa xác định kết quả. Tải lại trạng thái; giữ mã thao tác nếu cần kiểm lại việc thêm giỏ.";
        if(failure instanceof CheckoutRequestException error){status=error.status();code=error.code();message=error.getMessage();}
        else if(failure instanceof CartRequestException error){status=error.status();code=error.code();message=error.getMessage();}
        if(!ApiResponses.isApi(request)){
            if(status==401)thesis.webplatform.account.AccountNavigation.rememberGet(request);
            if("/admin/payment-exceptions".equals(request.getRequestURI())){
                var page=new org.springframework.web.servlet.ModelAndView("admin/error");page.setStatus(HttpStatus.valueOf(status));
                page.addObject("status",status);page.addObject("message","Chưa thể đọc ngoại lệ thanh toán. Vui lòng thử lại sau.");
                page.addObject("returnUrl","/admin/payment-exceptions");page.addObject("returnLabel","Tải lại danh sách ngoại lệ");return page;
            }
            var page=new org.springframework.web.servlet.ModelAndView("order/error");page.setStatus(HttpStatus.valueOf(status));
            page.addObject("errorStatus",status);page.addObject("errorMessage",message);return page;
        }
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).header("Referrer-Policy","no-referrer").body(ApiResponses.error(code,message));
    }
}
