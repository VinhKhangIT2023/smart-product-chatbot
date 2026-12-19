package thesis.webplatform.account;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import thesis.webplatform.cart.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountNavigationTest {
    @Test void redirectsAcceptOnlyKnownGetRoutesAndBoundedPages() {
        for(String target:List.of("https://evil.test","//evil.test","/\\evil","/account/conversations?page=-1","/account/conversations?page=1000001","/account/conversations?page=1&next=//evil","/auth/logout","/api/chat/conversations","/account/%63onversations","/account/conversations#fragment"))assertThat(AccountNavigation.safe(target)).isNull();
        assertThat(AccountNavigation.safe("/account/conversations?page=0002")).isEqualTo("/account/conversations?page=2");
        var request=new MockHttpServletRequest("POST","/account/password");AccountNavigation.rememberGet(request);assertThat(request.getSession(false)).isNull();
    }
    @Test void loginUsesSavedHistoryButForcedPasswordAndCartMergeHavePrecedence() throws Exception {
        var carts=mock(CartService.class);var handler=new CartLoginSuccessHandler(carts);var account=mock(AccountPrincipal.class);
        var authentication=new UsernamePasswordAuthenticationToken(account,null,List.of());
        var request=new MockHttpServletRequest("GET","/account/conversations");request.setParameter("page","2");AccountNavigation.rememberGet(request);
        var response=new MockHttpServletResponse();handler.onAuthenticationSuccess(request,response,authentication);assertThat(response.getRedirectedUrl()).isEqualTo("/account/conversations?page=2");assertThat(AccountNavigation.target(request)).isNull();verifyNoInteractions(carts);
        AccountNavigation.remember(request,"/account/conversations?page=1");when(account.mustChangePassword()).thenReturn(true);response=new MockHttpServletResponse();handler.onAuthenticationSuccess(request,response,authentication);assertThat(response.getRedirectedUrl()).isEqualTo("/account/password");assertThat(AccountNavigation.target(request)).isEqualTo("/account/conversations?page=1");
        when(account.mustChangePassword()).thenReturn(false);request.setCookies(new jakarta.servlet.http.Cookie(CartCookie.NAME,"A".repeat(43)));when(carts.merge(eq(account),anyString())).thenReturn(new CartService.Merge(true,true));response=new MockHttpServletResponse();handler.onAuthenticationSuccess(request,response,authentication);assertThat(response.getRedirectedUrl()).isEqualTo("/cart");assertThat(AccountNavigation.target(request)).isNull();
    }
    @Test void failedMergeKeepsGuestSourceAndReturnsToCartWithoutReplaying() throws Exception {
        var carts=mock(CartService.class);var handler=new CartLoginSuccessHandler(carts);var account=mock(AccountPrincipal.class);
        var request=new MockHttpServletRequest();request.setCookies(new jakarta.servlet.http.Cookie(CartCookie.NAME,"A".repeat(43)));AccountNavigation.remember(request,"/account/conversations");
        when(carts.merge(eq(account),anyString())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("synthetic"));
        var response=new MockHttpServletResponse();handler.onAuthenticationSuccess(request,response,new UsernamePasswordAuthenticationToken(account,null,List.of()));
        assertThat(response.getRedirectedUrl()).isEqualTo("/cart");assertThat(response.getHeaders("Set-Cookie")).isEmpty();verify(carts,times(1)).merge(eq(account),anyString());
    }
}
