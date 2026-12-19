package thesis.webplatform.catalog.admin;

import java.util.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.CatalogRequestException;
import thesis.webplatform.config.ApiResponses;
import thesis.webplatform.media.MediaMetadataService;
import thesis.webplatform.media.MediaException;

@Controller
public class CatalogAdminController {
    private static final int MAX_STOCK_JSON=4096;
    private static final JsonMapper STOCK_JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private final CatalogAdminReadService catalog;
    private final CatalogAdminStockService stock;
    private final CatalogAdminCategoryService categoryWrites;
    private final CatalogAdminProductService products;
    private final CatalogArchiveService archive;
    private final ObjectProvider<MediaMetadataService> media;
    @Value("${thesis.media.enabled:false}") private boolean mediaEnabled;
    public CatalogAdminController(CatalogAdminReadService catalog,CatalogAdminStockService stock,CatalogAdminCategoryService categoryWrites,CatalogAdminProductService products,CatalogArchiveService archive,ObjectProvider<MediaMetadataService> media){this.catalog=catalog;this.stock=stock;this.categoryWrites=categoryWrites;this.products=products;this.archive=archive;this.media=media;}
    @GetMapping("/admin/products")
    public String products(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> params,Model model){
        var filter=filter(params);var page=catalog.list(actor,filter);model.addAttribute("catalog",page);model.addAttribute("filter",filter);
        model.addAttribute("productImages",catalog.previewImages(actor,page.items(),mediaEnabled));
        model.addAttribute("categories",catalog.categories(actor));model.addAttribute("categoryOperationKey",UUID.randomUUID().toString());model.addAttribute("mediaEnabled",mediaEnabled);return "admin/products";
    }
    @GetMapping("/api/admin/products") @ResponseBody
    public ResponseEntity<Map<String,Object>> list(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> params){return response(catalog.list(actor,filter(params)));}
    @GetMapping("/api/admin/products/{productId}") @ResponseBody
    public ResponseEntity<Map<String,Object>> detail(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId){return response(catalog.detail(actor,productId));}
    @GetMapping("/api/admin/categories") @ResponseBody
    public ResponseEntity<Map<String,Object>> categories(@AuthenticationPrincipal AccountPrincipal actor){return response(catalog.categories(actor));}
    @GetMapping("/admin/categories")
    public String categoryPage(@AuthenticationPrincipal AccountPrincipal actor,
                               @RequestParam(required=false) String keyword,
                               @RequestParam(required=false) String archived,
                               @RequestParam(required=false) String page,Model model){
        boolean showArchived=archived(archived);
        var filter=new CatalogAdminReadService.Filter(keyword,null,null,null,integer(page,0),30);
        String query=filter.keyword().toLowerCase(Locale.ROOT);
        var matches=catalog.categories(actor,showArchived).stream()
                .filter(c->c.displayPath().toLowerCase(Locale.ROOT).contains(query)).toList();
        int start=(int)Math.min(matches.size(),(long)filter.page()*filter.size());
        int end=Math.min(matches.size(),start+filter.size());
        model.addAttribute("categories",matches.subList(start,end));
        model.addAttribute("keyword",filter.keyword());
        model.addAttribute("archived",showArchived);
        model.addAttribute("page",filter.page());
        model.addAttribute("hasNext",end<matches.size());
        return "admin/categories";
    }
    @GetMapping("/admin/products/{productId}/archive")
    public String confirmProductArchive(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,Model model){
        var product=catalog.detail(actor,productId).product();
        model.addAttribute("product",product);
        model.addAttribute("itemName",product.title());
        model.addAttribute("alreadyArchived",product.archived());
        return "admin/catalog-archive";
    }
    @PostMapping("/admin/products/{productId}/archive")
    public String archiveProduct(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,
                                 @RequestParam("expected_revision") String expected,RedirectAttributes redirect){
        archive.product(actor,productId,number(expected));
        redirect.addFlashAttribute("productArchived",true);
        return "redirect:/admin/products";
    }
    @GetMapping("/admin/categories/{categoryId}/archive")
    public String confirmCategoryArchive(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String categoryId,Model model){
        var category=catalog.category(actor,categoryId);
        model.addAttribute("category",category);
        model.addAttribute("itemName",category.displayPath());
        model.addAttribute("alreadyArchived",category.archived());
        return "admin/catalog-archive";
    }
    @PostMapping("/admin/categories/{categoryId}/archive")
    public String archiveCategory(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String categoryId,RedirectAttributes redirect){
        archive.category(actor,categoryId);
        redirect.addFlashAttribute("categoryArchived",true);
        return "redirect:/admin/categories";
    }
    @GetMapping("/admin/products/new")
    public String newProduct(@AuthenticationPrincipal AccountPrincipal actor,Model model){return productForm(actor,null,model);}
    @GetMapping("/admin/products/{productId}/edit")
    public String editProduct(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,Model model){return productForm(actor,catalog.detail(actor,productId),model);}
    @PostMapping("/api/admin/products") @ResponseBody
    public ResponseEntity<Map<String,Object>> createProduct(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){
        String id=UUID.randomUUID().toString();return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(ApiResponses.success(products.create(actor,body(request,512*1024),id),id));
    }
    @PatchMapping("/api/admin/products/{productId}") @ResponseBody
    public ResponseEntity<Map<String,Object>> editProduct(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,HttpServletRequest request){
        String id=UUID.randomUUID().toString();return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(products.edit(actor,productId,body(request,512*1024),id),id));
    }
    @PostMapping("/api/admin/products/{productId}/disable") @ResponseBody
    public ResponseEntity<Map<String,Object>> disableProduct(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,HttpServletRequest request){
        String id=UUID.randomUUID().toString();return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(products.disable(actor,productId,stockBody(request),id),id));
    }
    @PostMapping("/admin/products")
    public String createProductForm(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> input,RedirectAttributes redirect){
        products.create(actor,formBody(input,true),UUID.randomUUID().toString());redirect.addAttribute("keyword",titleKeyword(input.get("title")));redirect.addFlashAttribute("productSaved",true);return "redirect:/admin/products";
    }
    @PostMapping("/admin/products/{productId}/edit")
    public String editProductForm(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,@RequestParam Map<String,String> input,RedirectAttributes redirect){
        var result=products.edit(actor,productId,formBody(input,false),UUID.randomUUID().toString());redirect.addAttribute("keyword",titleKeyword(input.get("title")));redirect.addFlashAttribute("UNCHANGED".equals(result.state())?"productUnchanged":"productSaved",true);return "redirect:/admin/products";
    }
    @PostMapping("/admin/products/{productId}/disable")
    public String disableProductForm(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,@RequestParam Map<String,String> input,RedirectAttributes redirect){
        products.disable(actor,productId,STOCK_JSON.createObjectNode().put("expected_revision",number(input.get("expected_revision"))),UUID.randomUUID().toString());redirect.addAttribute("keyword",productId);redirect.addFlashAttribute("productDisabled",true);return "redirect:/admin/products";
    }
    @PostMapping("/api/admin/categories") @ResponseBody
    public ResponseEntity<Map<String,Object>> createCategory(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){
        var input=stockBody(request);
        if(input==null||!input.isObject()||input.properties().stream().anyMatch(e->!Set.of("operation_key","name","parent_id").contains(e.getKey()))||!input.has("operation_key")||!input.get("operation_key").isString()||!input.has("name")||!input.get("name").isString()
                ||input.has("parent_id")&&!input.get("parent_id").isNull()&&!input.get("parent_id").isString())throw CatalogAdminReadService.invalid();
        String requestId=UUID.randomUUID().toString();var result=categoryWrites.create(actor,new CatalogAdminCategoryService.Input(input.get("operation_key").asString(),input.get("name").asString(),input.has("parent_id")&&!input.get("parent_id").isNull()?input.get("parent_id").asString():null),requestId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(result,requestId));
    }
    @PostMapping("/admin/categories")
    public String createCategoryForm(@AuthenticationPrincipal AccountPrincipal actor,@RequestParam Map<String,String> input,RedirectAttributes redirect){
        categoryWrites.create(actor,new CatalogAdminCategoryService.Input(input.get("operation_key"),input.get("name"),optional(input.get("parent_id"))),UUID.randomUUID().toString());
        redirect.addFlashAttribute("categoryCreated",true);return "redirect:/admin/products";
    }
    @PostMapping("/api/admin/products/{productId}/stock") @ResponseBody
    public ResponseEntity<Map<String,Object>> stock(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,HttpServletRequest request){
        JsonNode input=stockBody(request);
        if(input==null||!input.isObject()||input.size()!=3||!input.has("on_hand")||!input.has("expected_stock_version")||!input.has("reason")||!input.get("reason").isString())throw CatalogAdminReadService.invalid();
        String requestId=UUID.randomUUID().toString();var result=stock.adjust(actor,productId,new CatalogAdminStockService.Input(number(input.get("on_hand")),number(input.get("expected_stock_version")),input.get("reason").asString()),requestId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(result,requestId));
    }
    private static JsonNode stockBody(HttpServletRequest request){return body(request,MAX_STOCK_JSON);}
    private static JsonNode body(HttpServletRequest request,int limit){
        try{
            MediaType type=MediaType.parseMediaType(request.getContentType()==null?"":request.getContentType());
            if(!type.getType().equals("application")||!type.getSubtype().equals("json")||type.getCharset()!=null&&!type.getCharset().equals(StandardCharsets.UTF_8))throw new IllegalArgumentException();
        }catch(IllegalArgumentException e){throw new CatalogRequestException(415,"CATALOG_CONTENT_TYPE_INVALID","Cần gửi thông tin dạng JSON UTF-8.");}
        try{
            byte[] body=request.getInputStream().readNBytes(limit+1);
            if(body.length>limit)throw new CatalogRequestException(413,"CATALOG_REQUEST_TOO_LARGE","Thông tin quản trị vượt giới hạn cho phép.");
            String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
            return STOCK_JSON.readTree(text);
        }catch(CatalogRequestException e){throw e;}catch(Exception e){throw CatalogAdminReadService.invalid();}
    }
    private String productForm(AccountPrincipal actor,CatalogAdminReadService.Detail detail,Model model){
        if(detail!=null&&detail.product().archived())
            throw new CatalogRequestException(409,"PRODUCT_ARCHIVED","Sản phẩm đã lưu trữ.");
        model.addAttribute("categories",catalog.categories(actor));model.addAttribute("detail",detail);model.addAttribute("operationKey",UUID.randomUUID().toString());
        var fields=new LinkedHashMap<String,String>();fields.put("title",detail==null?"":detail.product().title());fields.put("category_id",detail==null?"":detail.product().category_id());fields.put("description",detail==null?null:detail.description());fields.put("pricing_mode",detail==null?"FIXED_VND":detail.product().pricing_mode());fields.put("source_price_usd",detail==null?null:detail.product().source_price_usd());fields.put("fixed_price_vnd",detail==null?null:detail.product().fixed_price_vnd());
        for(String key:CatalogProductInput.RAW)fields.put(key,detail==null||detail.attributes().path(key).isNull()||detail.attributes().path(key).isMissingNode()?null:detail.attributes().path(key).asString());model.addAttribute("fields",fields);
        var mediaPage=mediaEnabled?media.getObject().list(actor,0,100):new MediaMetadataService.Page(List.of(),0,0,100);var choices=mediaPage.items();model.addAttribute("mediaChoices",choices);model.addAttribute("mediaTotal",mediaPage.total());model.addAttribute("mediaEnabled",mediaEnabled);
        var slots=new ArrayList<Map<String,Object>>();for(int position=0;position<10;position++){
            var slot=new LinkedHashMap<String,Object>();slot.put("position",position);slot.put("asset_id",null);slot.put("url",null);slot.put("existingUnlisted",false);
            if(detail!=null)for(var image:detail.media())if(image.position()==position){slot.put("asset_id",image.asset_id());slot.put("url",image.external_https_url());slot.put("existingUnlisted",image.asset_id()!=null&&choices.stream().noneMatch(c->c.asset_id().equals(image.asset_id())));}
            slots.add(slot);
        }model.addAttribute("mediaSlots",slots);return "admin/product-form";
    }
    private static String titleKeyword(String title){
        String value=title.strip();return value.substring(0,value.offsetByCodePoints(0,Math.min(200,value.codePointCount(0,value.length()))));
    }
    private static JsonNode formBody(Map<String,String> input,boolean create){
        var body=STOCK_JSON.createObjectNode();body.put("title",input.get("title"));body.put("category_id",input.get("category_id"));body.put("pricing_mode",input.get("pricing_mode"));
        body.put("description",optional(input.get("description")));String mode=input.get("pricing_mode");
        if("USD_DERIVED".equals(mode)){body.put("source_price_usd",input.get("source_price_usd"));body.putNull("fixed_price_vnd");}else body.put("fixed_price_vnd",input.get("fixed_price_vnd"));
        if(create){body.put("operation_key",input.get("operation_key"));body.put("initial_stock",number(input.get("initial_stock")));}else body.put("expected_revision",number(input.get("expected_revision")));
        var attrs=body.putObject("attributes");for(String key:CatalogProductInput.RAW)attrs.put(key,optional(input.get(key)));
        var images=body.putArray("media");for(int position=0;position<10;position++){
            String asset=optional(input.get("asset_"+position)),url=optional(input.get("url_"+position));if(asset!=null||url!=null){var image=images.addObject();image.put("position",position);image.put("asset_id",asset);image.put("external_https_url",url);}
        }return body;
    }
    @PostMapping("/admin/products/{productId}/stock")
    public String stockForm(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String productId,@RequestParam Map<String,String> input,RedirectAttributes redirect){
        stock.adjust(actor,productId,new CatalogAdminStockService.Input(number(input.get("on_hand")),number(input.get("expected_stock_version")),input.get("reason")),UUID.randomUUID().toString());
        redirect.addFlashAttribute("stockUpdated",true);redirect.addAttribute("keyword",input.getOrDefault("keyword",""));redirect.addAttribute("page",integer(input.get("page"),0));return "redirect:/admin/products";
    }
    private static long number(JsonNode node){if(node==null||!node.isIntegralNumber()||!node.canConvertToLong()||node.asLong()<0)throw CatalogAdminReadService.invalid();return node.asLong();}
    private static long number(String value){try{if(value==null||!value.matches("[0-9]{1,19}"))throw CatalogAdminReadService.invalid();return Long.parseLong(value);}catch(NumberFormatException e){throw CatalogAdminReadService.invalid();}}
    private ResponseEntity<Map<String,Object>> response(Object data){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(data));}
    private static CatalogAdminReadService.Filter filter(Map<String,String> values){
        if(!Set.of("keyword","source","disabled","category_id","page","size","archived").containsAll(values.keySet()))throw CatalogAdminReadService.invalid();
        String disabled=optional(values.get("disabled"));Boolean flag=null;
        if(disabled!=null){if(!Set.of("true","false").contains(disabled))throw CatalogAdminReadService.invalid();flag=Boolean.valueOf(disabled);}
        return new CatalogAdminReadService.Filter(values.get("keyword"),optional(values.get("source")),flag,optional(values.get("category_id")),integer(values.get("page"),0),integer(values.get("size"),20),archived(values.get("archived")));
    }
    private static boolean archived(String value){
        if(value==null||value.equals("false"))return false;
        if(value.equals("true"))return true;
        throw CatalogAdminReadService.invalid();
    }
    private static String optional(String value){return value==null||value.isEmpty()?null:value;}
    private static int integer(String value,int fallback){if(value==null)return fallback;try{if(!value.matches("[0-9]{1,10}"))throw CatalogAdminReadService.invalid();return Integer.parseInt(value);}catch(NumberFormatException e){throw CatalogAdminReadService.invalid();}}
    @ExceptionHandler({CatalogRequestException.class,DataAccessException.class,MediaException.class})
    public Object error(Exception failure,HttpServletRequest request,Model model){
        int status=503;String code="CATALOG_UNAVAILABLE",message="Chưa thể xử lý dữ liệu quản trị. Vui lòng thử lại sau.";
        if(failure instanceof CatalogRequestException e){status=e.status();code=e.code();message=e.getMessage();}
        if(failure instanceof MediaException e){status=e.status();code=e.code();message="Chưa thể dùng ảnh đã chọn. Vui lòng kiểm tra ảnh hoặc chọn ảnh khác.";}
        if(ApiResponses.isApi(request))return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(ApiResponses.error(code,message));
        model.addAttribute("status",status);model.addAttribute("message",message);boolean categories=request.getRequestURI().startsWith(request.getContextPath()+"/admin/categories");
        model.addAttribute("returnUrl",categories?"/admin/categories":"/admin/products");
        model.addAttribute("returnLabel",categories?"Về quản lý danh mục":"Tải lại danh sách sản phẩm");return new org.springframework.web.servlet.ModelAndView("admin/error",model.asMap(),HttpStatus.valueOf(status));
    }
}
