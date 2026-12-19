package thesis.webplatform;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import jakarta.servlet.http.HttpServletRequest;
import thesis.webplatform.account.*;
import thesis.webplatform.catalog.admin.CatalogAdminReadService;
import thesis.webplatform.config.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Render existing templates with synthetic models; no database or live account mutation. */
@WebMvcTest(value=UiShellTest.Probe.class,properties="thesis.media.enabled=true")
@Import({SecurityConfig.class,PasswordConfig.class,UiShellTest.Probe.class})
@ActiveProfiles("web-foundation-test")
class UiShellTest {
    @Autowired MockMvc mvc;
    @MockitoBean UserDetailsService users;
    @MockitoBean AccountRepository accounts;
    @MockitoBean thesis.webplatform.cart.CartLoginSuccessHandler cartLogin;

    @Test void memberShellRendersExistingScreensAndPostLogout() throws Exception {
        for(String route:List.of("/account/password","/account/orders","/account/conversations")) {
            String html=mvc.perform(get(route).with(user("fixture-member").roles("MEMBER")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(html).contains("class=\"role-sidebar\"","action=\"/auth/logout\"","name=\"_csrf\"","id=\"main-content\"")
                    .doesNotContain("href=\"/admin/users\"");
        }
    }

    @Test void adminShellRendersAllAdminEntriesAndCurrentItem() throws Exception {
        for(String route:List.of("/admin/users","/admin/products","/admin/media","/admin/statistics","/admin/payment-exceptions")) {
            String html=mvc.perform(get(route).with(user("fixture-admin").roles("ADMIN")))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(html).contains("Điều hướng quản trị","href=\"/admin/media\"","aria-current=\"page\"","action=\"/auth/logout\"");
            mvc.perform(get(route).with(user("fixture-member").roles("MEMBER"))).andExpect(status().isForbidden());
        }
    }

    @Test void forcedPasswordShellExposesOnlyPasswordAndLogout() throws Exception {
        var principal=mock(AccountPrincipal.class);var account=mock(Account.class);
        when(principal.id()).thenReturn(9L);when(principal.getUsername()).thenReturn("fixture");
        doReturn(List.of(new SimpleGrantedAuthority("ROLE_MEMBER"))).when(principal).getAuthorities();
        when(principal.mustChangePassword()).thenReturn(true);when(principal.isCurrent(account)).thenReturn(true);
        when(accounts.findById(9L)).thenReturn(Optional.of(account));
        String html=mvc.perform(get("/account/password").servletPath("/account/password").with(user(principal))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("action=\"/auth/password/change\"","action=\"/auth/logout\"")
                .doesNotContain("role-sidebar","href=\"/products\"","href=\"/chat\"");
        mvc.perform(get("/account/orders").servletPath("/account/orders").with(user(principal))).andExpect(status().isForbidden());
        mvc.perform(get("/css/app.css").servletPath("/css/app.css").with(user(principal))).andExpect(status().isOk());
    }

    @Controller
    static class Probe {
        @GetMapping({"/account/password","/account/orders","/account/conversations","/admin/users","/admin/products","/admin/media","/admin/statistics","/admin/payment-exceptions"})
        String render(HttpServletRequest request, Model model) {
            return switch(request.getRequestURI()) {
                case "/account/password" -> "account/password";
                case "/account/orders" -> "order/list";
                case "/account/conversations" -> "chat/history";
                case "/admin/users" -> {
                    model.addAttribute("users",new AdminAccountService.Page(List.of(),0,0,20));
                    model.addAttribute("filter",new AdminAccountService.Filter("",null,null,null,0,20));
                    model.addAttribute("mediaEnabled",true);yield "admin/users";
                }
                case "/admin/products" -> {
                    model.addAttribute("catalog",new CatalogAdminReadService.Page(List.of(),0,0,20,"AVAILABLE"));
                    model.addAttribute("filter",new CatalogAdminReadService.Filter("",null,null,null,0,20));
                    model.addAttribute("categories",List.of());model.addAttribute("productImages",Map.of());
                    model.addAttribute("mediaEnabled",true);model.addAttribute("categoryOperationKey","fixture-only");yield "admin/products";
                }
                case "/admin/media" -> "admin/media";
                case "/admin/statistics" -> "admin/statistics";
                default -> "order/exceptions";
            };
        }
    }
}
