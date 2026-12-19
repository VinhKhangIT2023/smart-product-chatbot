package thesis.webplatform.catalog.admin;

import jakarta.servlet.http.*;
import java.nio.charset.*;
import java.nio.ByteBuffer;
import java.util.*;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.CatalogRequestException;
import thesis.webplatform.config.ApiResponses;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

/** Bounded owner/tab RAM drafts, never catalog data or a business operation receipt. */
@RestController
public class CatalogAdminUiController {
 private static final String KEY=CatalogAdminUiController.class.getName();
 private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
 private final CatalogAdminReadService reads;
 public CatalogAdminUiController(CatalogAdminReadService reads){this.reads=reads;}
 private static final class Tab {long revision;final Map<String,JsonNode> entries=new LinkedHashMap<>();}
 private static final class Store {final String owner,scope=UUID.randomUUID().toString();final Map<String,Tab> tabs=new LinkedHashMap<>();Store(String owner){this.owner=owner;}}
 public record State(String scope,long revision,Map<String,JsonNode> entries){@Override public String toString(){return "AdminCatalogUiState[redacted]";}}
 private static String owner(AccountPrincipal p){if(p==null)throw failure(401,"AUTHENTICATION_REQUIRED","Vui lòng đăng nhập.");return p.id()+":"+p.securityRevision();}
 private static void current(HttpSession s,AccountPrincipal p){var value=s.getAttribute(org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);if(value instanceof org.springframework.security.core.context.SecurityContext c&&c.getAuthentication()!=null&&c.getAuthentication().getPrincipal() instanceof AccountPrincipal actual&&!owner(actual).equals(owner(p)))throw changed();}
 private static Tab tab(Store s,String id){uuid(id);if(!s.tabs.containsKey(id)&&s.tabs.size()>=4)throw failure(409,"ADMIN_UI_LIMIT","Đã giữ bốn tab quản trị. Kiểm các bản nhập trước khi tiếp tục.");return s.tabs.computeIfAbsent(id,k->new Tab());}
 @GetMapping("/api/admin/catalog-ui")
 public ResponseEntity<Map<String,Object>> get(@AuthenticationPrincipal AccountPrincipal p,@RequestParam String tab,HttpServletRequest req){reads.authorizeUi(p);var session=req.getSession();synchronized(session){current(session,p);var old=session.getAttribute(KEY);Store s=old instanceof Store v&&v.owner.equals(owner(p))?v:new Store(owner(p));session.setAttribute(KEY,s);return ok(s,tab(s,tab));}}
 @PutMapping("/api/admin/catalog-ui")
 public ResponseEntity<Map<String,Object>> put(@AuthenticationPrincipal AccountPrincipal p,@RequestParam String tab,HttpServletRequest req){
  reads.authorizeUi(p);JsonNode input;
  try{var type=MediaType.parseMediaType(Objects.toString(req.getContentType(),""));if(!"application".equals(type.getType())||!"json".equals(type.getSubtype())||type.getCharset()!=null&&!StandardCharsets.UTF_8.equals(type.getCharset()))throw invalid();byte[] bytes=req.getInputStream().readNBytes(2097153);if(bytes.length>2097152)throw invalid();String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();input=JSON.readTree(text);}catch(CatalogRequestException e){throw e;}catch(Exception e){throw invalid();}
  if(input==null||!input.isObject()||input.size()!=4||!input.has("scope")||!input.path("scope").isString()||!input.path("revision").isIntegralNumber()||!input.path("revision").canConvertToLong()||!input.path("slot").isString()||!input.has("value"))throw invalid();
  String slot=input.path("slot").asString();JsonNode v=input.path("value");validate(slot,v);
  var session=req.getSession(false);if(session==null)throw changed();synchronized(session){current(session,p);var old=session.getAttribute(KEY);if(!(old instanceof Store s)||!s.owner.equals(owner(p)))throw changed();var t=tab(s,tab);if(!s.scope.equals(input.path("scope").asString())||t.revision!=input.path("revision").longValue())throw changed();if(t.revision>=Integer.MAX_VALUE)throw changed();
   var next=new LinkedHashMap<>(t.entries);if(v.isNull())next.remove(slot);else next.put(slot,v.deepCopy());if(next.size()>6||JSON.writeValueAsBytes(next).length>2097152)throw failure(409,"ADMIN_UI_LIMIT","Có nhiều bản nhập đang giữ. Đối chiếu trước khi mở thêm form.");t.entries.clear();t.entries.putAll(next);t.revision++;return ok(s,t);}
 }
 private static void validate(String slot,JsonNode v){
  if(!slot.equals("list")&&!slot.equals("category")&&!slot.equals("upload")&&!slot.matches("(?:stock|disable):[A-Za-z0-9_-]{1,64}")&&!slot.matches("form:(new|[A-Za-z0-9_-]{1,64})"))throw invalid();if(v.isNull())return;
  if(slot.equals("list")){text(v,2000);if(!v.asString().matches("/admin/products(?:\\?[A-Za-z0-9%_+&=.-]*)?"))throw invalid();return;}
  if(!v.isObject()||v.size()!=3||!v.has("fields")||!v.has("attempt")||!v.has("outcome")||!v.path("fields").isObject())throw invalid();
  Set<String> allowed=new HashSet<>(CatalogProductInput.RAW);allowed.addAll(Set.of("title","category_id","description","pricing_mode","source_price_usd","fixed_price_vnd","initial_stock","operation_key","expected_revision","name","parent_id","product_id","on_hand","reason","expected_stock_version"));for(int i=0;i<10;i++){allowed.add("asset_"+i);allowed.add("url_"+i);}
  for(var field:v.path("fields").properties()){if(!allowed.contains(field.getKey()))throw invalid();text(field.getValue(),70000);}
  if(!v.path("attempt").isNull()){text(v.path("attempt"),524288);try{JsonNode body=JSON.readTree(v.path("attempt").asString());if(!body.isObject())throw invalid();
   if(slot.startsWith("form:"))CatalogProductInput.shape(body,slot.equals("form:new"));
   else {Set<String> keys=slot.equals("category")?Set.of("operation_key","name","parent_id"):slot.startsWith("stock:")?Set.of("on_hand","expected_stock_version","reason"):slot.startsWith("disable:")?Set.of("expected_revision"):Set.of();if(body.size()!=keys.size()||body.properties().stream().anyMatch(e->!keys.contains(e.getKey())))throw invalid();}
  }catch(RuntimeException e){throw invalid();}}
  text(v.path("outcome"),16);if(!Set.of("draft","pending","unknown","done","refused").contains(v.path("outcome").asString()))throw invalid();
 }
 private static void text(JsonNode n,int max){if(!n.isString()||n.asString().codePointCount(0,n.asString().length())>max||n.asString().indexOf('\0')>=0)throw invalid();String s=n.asString();for(int i=0;i<s.length();i++){char c=s.charAt(i);if(Character.isLowSurrogate(c)||Character.isHighSurrogate(c)&&(++i>=s.length()||!Character.isLowSurrogate(s.charAt(i))))throw invalid();}}
 private static void uuid(String id){try{if(!UUID.fromString(id).toString().equals(id))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
 private static ResponseEntity<Map<String,Object>> ok(Store s,Tab t){return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Referrer-Policy","no-referrer").body(ApiResponses.success(new State(s.scope,t.revision,Map.copyOf(t.entries))));}
 private static CatalogRequestException changed(){return failure(409,"ADMIN_UI_CHANGED","Phiên hoặc bản nhập đã đổi. Tải lại để đối chiếu; chưa tự gửi lại thao tác.");}
 private static CatalogRequestException invalid(){return failure(422,"INVALID_ADMIN_UI","Chưa giữ được bản nhập. Kiểm độ dài dữ liệu; chưa chuyển trang hoặc gửi thao tác.");}
 private static CatalogRequestException failure(int status,String code,String message){return new CatalogRequestException(status,code,message);}
 @ExceptionHandler(CatalogRequestException.class) public ResponseEntity<Map<String,Object>> error(CatalogRequestException e){return ResponseEntity.status(e.status()).cacheControl(CacheControl.noStore()).body(ApiResponses.error(e.code(),e.getMessage()));}
 @ExceptionHandler(org.springframework.dao.DataAccessException.class) public ResponseEntity<Map<String,Object>> unavailable(){return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).body(ApiResponses.error("CATALOG_UNAVAILABLE","Chưa kiểm tra được quyền hoặc bản nhập quản trị. Vui lòng thử lại sau."));}
}
