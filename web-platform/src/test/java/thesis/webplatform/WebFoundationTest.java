package thesis.webplatform;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.core.userdetails.UserDetailsService;
import thesis.webplatform.account.AccountRepository;
import thesis.webplatform.catalog.HomeController;
import thesis.webplatform.catalog.CatalogController;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.catalog.CatalogRequestException;
import thesis.webplatform.config.SecurityConfig;
import thesis.webplatform.config.PasswordConfig;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@WebMvcTest({HomeController.class, CatalogController.class})
@Import({SecurityConfig.class, PasswordConfig.class})
@ActiveProfiles("web-foundation-test")
class WebFoundationTest {
    @Autowired MockMvc mvc;
    @Autowired TemplateEngine templateEngine;
    @MockitoBean UserDetailsService users;
    @MockitoBean AccountRepository accounts;
    @MockitoBean thesis.webplatform.cart.CartLoginSuccessHandler cartLogin;
    @MockitoBean CatalogReadService catalog;

    @BeforeEach void unpublished() {
        when(catalog.list(any())).thenReturn(new CatalogReadService.Page("BOOTSTRAP",null,0,6,0,
                java.util.List.of(),java.util.List.of()));
    }

    @Test
    void publicHomeRendersVietnameseEmptyCatalog() throws Exception {
        mvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("lang=\"vi\"")))
                .andExpect(content().string(containsString("Danh mục đang được chuẩn bị")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"));
        mvc.perform(get("/css/app.css")).andExpect(status().isOk());
    }

    @Test
    void privateAndUnimplementedRoutesAreNotPublic() throws Exception {
        // W07 implements /admin; its real ADMIN access is covered by AdminAccountIT.
        mvc.perform(get("/admin")).andExpect(status().isUnauthorized());
        mvc.perform(get("/admin").with(user("test-member").roles("MEMBER"))).andExpect(status().isForbidden());
        for (String route : new String[]{"/admin/accounts", "/orders", "/history", "/error"}) {
            mvc.perform(get(route)).andExpect(status().isUnauthorized());
            // A test principal cannot bypass denial for features not yet implemented.
            mvc.perform(get(route).with(user("test-member").roles("ADMIN")))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void mutationRequiresCsrfAndStillCannotBypassAuthorization() throws Exception {
        mvc.perform(post("/")).andExpect(status().isForbidden());
        mvc.perform(post("/").with(csrf())).andExpect(status().isUnauthorized());
        mvc.perform(post("/admin/accounts").with(user("test-admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/admin/accounts").with(user("test-admin").roles("ADMIN")).with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    void templateEscapesPublishedContentAndPreservesExactMoney() throws Exception {
        var product = new CatalogReadService.Card("safe-id","<script>alert('x')</script>",null,"<b>category</b>",null,
                java.util.Map.of(),null,java.util.List.of(),"9007199254740993","FIXED_VND",null,"gen","AVAILABLE",null);
        when(catalog.list(any())).thenReturn(new CatalogReadService.Page("AVAILABLE","gen",0,6,1,
                java.util.List.of(product),java.util.List.of()));
        String html = mvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("&lt;script&gt;", "9007199254740993 VND", "data-cart-product=\"safe-id\"")
                .doesNotContain("<script>alert", "<b>category</b>", "Danh mục sản phẩm chưa được thiết lập.");
        verify(catalog).list(new CatalogReadService.Filter("",null,null,null,0,6));
    }

    @Test void catalogFailureIs503AndNotEmptySuccess() throws Exception {
        when(catalog.list(any())).thenThrow(new CatalogRequestException(503,"CATALOG_UNAVAILABLE","internal"));
        mvc.perform(get("/")).andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("Chưa thể tải danh mục")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("internal"))));
    }

    @Test void publishedEmptyAndSwitchingAreDifferentFromBootstrap() throws Exception {
        when(catalog.list(any())).thenReturn(new CatalogReadService.Page("SWITCHING","gen",0,6,0,
                java.util.List.of(),java.util.List.of()));
        mvc.perform(get("/")).andExpect(status().isOk())
                .andExpect(content().string(containsString("Danh mục đang cập nhật")))
                .andExpect(content().string(containsString("Chưa có sản phẩm hiển thị")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("Sản phẩm chưa được công bố"))));
    }

    @Test void sharedNavigationFollowsRoleWithoutGrantingPermissions() throws Exception {
        String guest=mvc.perform(get("/")).andReturn().getResponse().getContentAsString();
        assertThat(guest).contains("href=\"/auth/login\"").doesNotContain("href=\"/admin/users\"");
        String member=mvc.perform(get("/").with(user("fixture-member").roles("MEMBER"))).andReturn().getResponse().getContentAsString();
        assertThat(member).contains("href=\"/account/orders\"", "action=\"/auth/logout\"", "name=\"_csrf\"")
                .doesNotContain("href=\"/auth/login\"", "href=\"/admin/users\"");
        String admin=mvc.perform(get("/").with(user("fixture-admin").roles("ADMIN"))).andReturn().getResponse().getContentAsString();
        assertThat(admin).contains("href=\"/admin/users\"");
    }

    @Test void detailKeepsSourceFieldsGalleryExactMoneyAndUnavailablePurchase() throws Exception {
        var attributes=new java.util.HashMap<String,String>();attributes.put("brand",null);attributes.put("color_raw","<b>nguồn</b>");
        when(catalog.detail("fixture")).thenReturn(new CatalogReadService.Card("fixture","Tên <script>text</script>","category","Danh mục",null,
                attributes,"https://example.test/1.jpg",java.util.List.of("https://example.test/1.jpg","https://example.test/2.jpg"),"9007199254740993","USD_DERIVED","fx","generation","PRICE_UNAVAILABLE","Tỷ giá đã hết hạn"));
        String html=mvc.perform(get("/products/fixture")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("product-detail","data-price=\"9007199254740993\"","data-detail-image=\"https://example.test/2.jpg\"","Tạm chưa thể thêm vào giỏ","disabled","Chưa có thông tin","&lt;b&gt;nguồn&lt;/b&gt;","id=\"chat-launcher\"")
                .doesNotContain("<script>text</script>","<b>nguồn</b>");
    }

    @Test void missingProductHasC3ErrorAndRetains404() throws Exception {
        when(catalog.detail("missing")).thenThrow(new CatalogRequestException(404,"PRODUCT_NOT_FOUND","Không tìm thấy sản phẩm đang được công bố."));
        mvc.perform(get("/products/missing")).andExpect(status().isNotFound()).andExpect(content().string(containsString("Không tìm thấy sản phẩm")))
                .andExpect(content().string(containsString("catalog-error")));
    }

    @Test void listRetainsSupportedFilterAndPagingContracts() throws Exception {
        when(catalog.list(any())).thenReturn(new CatalogReadService.Page("AVAILABLE","gen",1,6,20,
                java.util.List.of(),java.util.List.of()));
        String html=mvc.perform(get("/products").param("keyword","Glass").param("page","1").param("size","6"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("keyword=Glass", "page=0", "page=2", "size=6", "Trang này không có sản phẩm");
        mvc.perform(get("/products").param("min_price_vnd","bad")).andExpect(status().isBadRequest());
    }
}
