package thesis.webplatform;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.stereotype.Controller;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.catalog.admin.CatalogAdminReadService;
import thesis.webplatform.config.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Complete template inventory using production Thymeleaf/security and synthetic models.
 * The probe exists only in this test. Real controller contracts remain covered by their MVC tests.
 * No JDBC, business service, email or provider is loaded. */
@WebMvcTest(C3AllPagesTest.Probe.class)
@Import({SecurityConfig.class,PasswordConfig.class, C3AllPagesTest.Probe.class})
@ActiveProfiles("web-foundation-test")
class C3AllPagesTest {
    @Autowired MockMvc mvc;
    @MockitoBean UserDetailsService users;
    @MockitoBean AccountRepository accounts;
    @MockitoBean thesis.webplatform.cart.CartLoginSuccessHandler login;
    record Screen(String label,String template,String route,String role,String variant) {}
    static Screen s(String template,String route,String role){return new Screen(template.replace('/','-'),template,route,role,"");}
    static final List<Screen> SCREENS=new ArrayList<>(List.of(
        s("home","/","GUEST"),s("catalog/list","/products","GUEST"),s("catalog/detail","/products/SYNTHETIC_C3","GUEST"),s("catalog/error","/products/missing","GUEST"),
        s("chat/chat","/chat","GUEST"),s("chat/history","/account/conversations","MEMBER"),
        s("account/login","/auth/login","GUEST"),s("account/register","/auth/register","GUEST"),s("account/registered","/auth/register","GUEST"),
        s("account/password","/account/password","MEMBER"),s("account/email-request","/auth/password/forgot","GUEST"),s("account/email-token","/auth/email/verify","GUEST"),
        s("cart/cart","/cart","GUEST"),s("checkout/checkout","/checkout","MEMBER"),s("order/list","/account/orders","MEMBER"),s("order/detail","/account/orders/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","MEMBER"),
        s("order/error","/account/orders/missing","MEMBER"),s("payment/return","/payments/vnpay/return","GUEST"),s("order/exceptions","/admin/payment-exceptions","ADMIN"),
        s("admin/products","/admin/products","ADMIN"),s("admin/product-form","/admin/products/new","ADMIN"),s("admin/media","/admin/media","ADMIN"),s("admin/users","/admin/users","ADMIN"),
        s("admin/statistics","/admin/statistics","ADMIN"),s("admin/error","/admin/users","ADMIN"),s("error/401","/checkout","GUEST"),s("error/403","/admin/users","MEMBER"),
        new Screen("password-forced","account/password","/account/password","FORCED",""),
        new Screen("email-resend","account/email-request","/auth/email/resend-verification","GUEST","resend"),
        new Screen("email-reset","account/email-token","/auth/password/reset","GUEST","reset"),
        new Screen("email-invalid","account/email-token","/auth/email/verify","GUEST","invalid"),
        new Screen("register-errors","account/register","/auth/register","GUEST","errors"),
        new Screen("home-empty","home","/","GUEST","empty"),new Screen("home-bootstrap","home","/","GUEST","bootstrap"),new Screen("home-error","home","/","GUEST","error"),
        new Screen("detail-unavailable","catalog/detail","/products/SYNTHETIC_C3","GUEST","unavailable"),
        new Screen("catalog-empty","catalog/list","/products","GUEST","empty"),new Screen("history-error","chat/history","/account/conversations","MEMBER","error"),
        new Screen("admin-edit","admin/product-form","/admin/products/SYNTHETIC_C3/edit","ADMIN","edit"),
        new Screen("admin-media-off","admin/product-form","/admin/products/new","ADMIN","media-off")
    ));
    AccountPrincipal principal(String role) {
        var p=mock(AccountPrincipal.class);var a=mock(Account.class);
        when(p.id()).thenReturn(91L);when(p.securityRevision()).thenReturn(1L);when(p.role()).thenReturn(role.equals("ADMIN")?Account.Role.ADMIN:Account.Role.MEMBER);
        when(p.getUsername()).thenReturn("synthetic@example.invalid");when(p.mustChangePassword()).thenReturn(role.equals("FORCED"));when(p.isCurrent(a)).thenReturn(true);
        doReturn(List.of(new SimpleGrantedAuthority(role.equals("ADMIN")?"ROLE_ADMIN":"ROLE_MEMBER"))).when(p).getAuthorities();when(accounts.findById(91L)).thenReturn(Optional.of(a));return p;
    }
    @Test void allPageTemplatesAndVariantsRenderWithCurrentSharedFragments() throws Exception {
        String output=System.getProperty("s07.renderDir");Path dir=null;
        if(output!=null){dir=Path.of(output).toAbsolutePath().normalize();if(!dir.endsWith(Path.of("2026-10-26-M8-5-S07/browser-fixtures")))throw new IllegalArgumentException("Unsafe fixture output");Files.createDirectories(dir);}
        List<String> manifest=new ArrayList<>(List.of("label\ttemplate\troute\trole\tvariant"));
        for(int i=0;i<SCREENS.size();i++) {
            Screen screen=SCREENS.get(i);String renderRoute=screen.role.equals("FORCED")?"/account/password":"/products/__s07";
            var request=get(renderRoute).servletPath(renderRoute).param("screen",String.valueOf(i));
            if(!screen.role.equals("GUEST"))request.with(user(principal(screen.role)));
            String html=mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(html).as(screen.label).contains("<h1").doesNotContain("th:replace=","th:href=");
            // The public payment return deliberately has no session shell, script or remote assets.
            if(screen.template.equals("payment/return"))assertThat(html).contains("<main>","background:#e9eff5").doesNotContain("<script","store-header");
            else assertThat(html).contains("id=\"main-content\"","class=\"skip-link\"","/css/app.css");
            if(screen.role.equals("FORCED"))assertThat(html).doesNotContain("role-sidebar","href=\"/products\"","id=\"chat-app\"");
            if(screen.template.startsWith("account/"))assertThat(html).doesNotContain("id=\"chat-app\"");
            if(dir!=null){String safe=html.replaceAll("((?:name=\"_csrf\"[^>]*value=\"|id=\"chat-csrf\"[^>]*value=\"|name=\"purchase-csrf\"[^>]*content=\"))[^\"]*","$1fixture-csrf");
                safe=safe.replace("</body>","<p class=\"fixture-marker\" style=\"position:fixed;bottom:0;left:0;z-index:1000;background:#dce9f4;color:#242b33;font-size:12px;margin:0;padding:4px\">Fixture S07 · Thymeleaf thật, model tổng hợp · không dữ liệu live</p></body>");Files.writeString(dir.resolve(screen.label+".html"),safe);}
            manifest.add(String.join("\t",screen.label,screen.template,screen.route,screen.role,screen.variant));
        }
        if(dir!=null)Files.write(dir.resolve("manifest.tsv"),manifest);
    }
    @Test void roleMatrixCoversMemberAdminAndForcedPasswordRoutesAndPrivateScripts() throws Exception {
        List<String> member=List.of("/checkout","/account/orders","/account/orders/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","/account/conversations","/js/customer-orders.js","/js/checkout.js");
        List<String> admin=List.of("/admin/users","/admin/products","/admin/products/new","/admin/products/SYNTHETIC_C3/edit","/admin/media","/admin/statistics","/admin/payment-exceptions","/js/admin-operations.js","/js/admin-users.js","/js/statistics.js");
        for(String role:List.of("GUEST","MEMBER","ADMIN","FORCED"))for(String route:java.util.stream.Stream.concat(member.stream(),admin.stream()).toList()) {
            var req=get(route).servletPath(route);if(!role.equals("GUEST"))req.with(user(principal(role)));
            int expected=role.equals("GUEST")?401:role.equals("FORCED")||role.equals("MEMBER")&&admin.contains(route)?403:200;
            mvc.perform(req).andExpect(status().is(expected));
        }
    }
    @Controller static class Probe {
        @GetMapping({"/checkout","/account/orders","/account/orders/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa","/account/conversations","/admin/users","/admin/products","/admin/products/new","/admin/products/SYNTHETIC_C3/edit","/admin/media","/admin/statistics","/admin/payment-exceptions"})
        @ResponseBody String permitted(){return "Only a test probe; no business service";}
        @GetMapping({"/products/__s07","/account/password"}) String render(@RequestParam int screen, Authentication authentication,Model m) {
            Screen s=SCREENS.get(screen);boolean member=!s.role.equals("GUEST"),admin=s.role.equals("ADMIN"),forced=s.role.equals("FORCED"),media=!s.variant.equals("media-off");
            m.addAttribute("ui",new UiLayoutAdvice.Layout(member,admin,forced,media,s.route));m.addAttribute("uiChatAvailable",false);m.addAttribute("uiAdminOwner",admin?"91:1":"");
            m.addAttribute("status",404);m.addAttribute("message","Thông báo tổng hợp dùng kiểm giao diện.");m.addAttribute("errorStatus",404);m.addAttribute("errorMessage",null);
            m.addAttribute("reset",!s.variant.equals("resend")&&!s.template.equals("account/email-token"));
            if(s.variant.equals("reset"))m.addAttribute("reset",true);
            m.addAttribute("token","fixture-token");m.addAttribute("invalid",s.variant.equals("invalid"));m.addAttribute("formEmail","");m.addAttribute("formName","");
            if(s.variant.equals("errors"))m.addAttribute("errors",Map.of("email","Nhập email hợp lệ.","password","Kiểm mật khẩu tổng hợp."));
            var card=new CatalogReadService.Card("SYNTHETIC_C3","Tên sản phẩm dài có dấu · "+"không gian sống ".repeat(9),null,"Danh mục tổng hợp",null,Map.of(),"/fixture-image-missing",List.of("/fixture-image-missing"),"9007199254740993","FIXED_VND",null,"fixture",s.variant.equals("unavailable")?"PRICE_UNAVAILABLE":"AVAILABLE",null);
            var empty=s.variant.equals("empty");
            m.addAttribute("catalog",new CatalogReadService.Page("AVAILABLE",s.variant.equals("bootstrap")?null:"fixture",0,6,empty?0:1,empty?List.of():List.of(card),List.of()));
            m.addAttribute("filter",new CatalogReadService.Filter("",null,null,null,0,6));m.addAttribute("product",card);m.addAttribute("catalogError",s.variant.equals("error"));
            m.addAttribute("history",new thesis.webplatform.chat.ConversationHistoryService.Page(List.of(),0,"0",false));m.addAttribute("historyDates",Map.of());
            if(s.template.equals("chat/history")&&s.variant.equals("error")){m.addAttribute("history",null);m.addAttribute("errorMessage","Chưa đọc được lịch sử tổng hợp.");}
            if(s.template.startsWith("admin/")) {
                m.addAttribute("catalog",new CatalogAdminReadService.Page(List.of(),0,0,20,"AVAILABLE"));m.addAttribute("filter",new CatalogAdminReadService.Filter("",null,null,null,0,20));
                m.addAttribute("categories",List.of());m.addAttribute("productImages",Map.of());m.addAttribute("mediaEnabled",media);m.addAttribute("categoryOperationKey","aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
            }
            if(s.template.equals("admin/users")){m.addAttribute("users",new AdminAccountService.Page(List.of(),0,0,20));m.addAttribute("filter",new AdminAccountService.Filter("",null,null,null,0,20));}
            Map<String,String> fields=new HashMap<>();for(String field:List.of("title","category_id","description","brand","color_raw","material","product_dimensions_raw","size_raw","style","features","fixed_price_vnd","source_price_usd"))fields.put(field,"");fields.put("pricing_mode","FIXED_VND");
            m.addAttribute("fields",fields);m.addAttribute("mediaSlots",List.of());m.addAttribute("mediaChoices",List.of());m.addAttribute("mediaTotal",0);m.addAttribute("operationKey","aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
            m.addAttribute("detail",null);
            if(s.variant.equals("edit")){var p=new CatalogAdminReadService.Product("SYNTHETIC_C3","ADMIN","Sản phẩm tổng hợp",null,"Danh mục","FIXED_VND",null,"100000","1",false,"10","0","10","0","1");m.addAttribute("detail",new CatalogAdminReadService.Detail(p,null,null,List.of()));}
            m.addAttribute("orderId","aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
            return s.template;
        }
    }
}
