package thesis.webplatform.catalog;

import java.math.BigDecimal;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import thesis.webplatform.config.ApiResponses;

@Controller
public class CatalogController {
    private final CatalogReadService catalog;
    public CatalogController(CatalogReadService catalog) { this.catalog=catalog; }
    private CatalogReadService.Filter filter(String keyword,String category,BigDecimal min,BigDecimal max,int page,int size) {
        return new CatalogReadService.Filter(keyword,category,min,max,page,size);
    }
    @GetMapping("/products")
    public String list(@RequestParam(defaultValue="") String keyword,@RequestParam(name="category_id",required=false) String category,
                       @RequestParam(name="min_price_vnd",required=false) BigDecimal min,@RequestParam(name="max_price_vnd",required=false) BigDecimal max,
                       @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,Model model) {
        var filter=filter(keyword,category,min,max,page,size);
        model.addAttribute("catalog",catalog.list(filter)); model.addAttribute("filter",filter);
        return "catalog/list";
    }
    @GetMapping("/products/{productId}")
    public String detail(@PathVariable String productId,Model model) { model.addAttribute("product",catalog.detail(productId)); return "catalog/detail"; }
    @GetMapping("/api/products") @ResponseBody
    public Map<String,Object> apiList(@RequestParam(defaultValue="") String keyword,@RequestParam(name="category_id",required=false) String category,
                       @RequestParam(name="min_price_vnd",required=false) BigDecimal min,@RequestParam(name="max_price_vnd",required=false) BigDecimal max,
                       @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size) {
        var result=catalog.list(filter(keyword,category,min,max,page,size));
        if (result.generation_id()==null) throw new CatalogRequestException(503,"CATALOG_NOT_READY","Danh mục sản phẩm đang được chuẩn bị, chưa có bản công bố.");
        return ApiResponses.success(result);
    }
    @GetMapping("/api/products/{productId}") @ResponseBody
    public Map<String,Object> apiDetail(@PathVariable String productId) { return ApiResponses.success(catalog.detail(productId)); }
    @ExceptionHandler({CatalogRequestException.class,MethodArgumentTypeMismatchException.class,DataAccessException.class})
    public Object error(Exception exception,HttpServletRequest request,Model model) {
        int status=503; String code="CATALOG_UNAVAILABLE",message="Chưa thể tải danh mục sản phẩm. Vui lòng thử lại sau.";
        if (exception instanceof CatalogRequestException e) { status=e.status(); code=e.code(); message=e.getMessage(); }
        else if (exception instanceof MethodArgumentTypeMismatchException) { status=400; code="INVALID_FILTER"; message="Kiểu dữ liệu bộ lọc không hợp lệ."; }
        if (ApiResponses.isApi(request)) return ResponseEntity.status(status).body(ApiResponses.error(code,message));
        model.addAttribute("message",message); model.addAttribute("status",status);
        return new org.springframework.web.servlet.ModelAndView("catalog/error",model.asMap(),org.springframework.http.HttpStatus.valueOf(status));
    }
}
