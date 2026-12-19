package thesis.webplatform.cart;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

class CartInputCookieTest {
    final ObjectMapper json=new ObjectMapper();
    @Test void quantitiesAndVersionsUseExactLongIntegers(){
        assertThat(CartInput.set(json.readTree("{\"quantity\":9223372036854775807,\"expected_cart_version\":9007199254740993}")).expectedVersion()).isEqualTo(9007199254740993L);
        for(String value:new String[]{"0","-1","1.0","\"1\"","true","null","9223372036854775808"})assertThatThrownBy(()->CartInput.set(json.readTree("{\"quantity\":"+value+",\"expected_cart_version\":0}"))).isInstanceOf(CartRequestException.class);
    }
    @Test void inputDoesNotAcceptOwnerPriceOrUnknownFields(){
        assertThatThrownBy(()->CartInput.set(json.readTree("{\"quantity\":1,\"expected_cart_version\":0,\"account_id\":1}"))).isInstanceOf(CartRequestException.class);
        assertThatThrownBy(()->CartInput.add(json.readTree("{\"operation_key\":\"00112233-4455-6677-8899-aabbccddeeff\",\"product_id\":\"x\",\"price\":1}"))).isInstanceOf(CartRequestException.class);
        assertThatThrownBy(()->new CartInput.Add("00112233-4455-6677-8899-AABBCCDDEEFF","x",1)).isInstanceOf(CartRequestException.class);
        assertThatThrownBy(()->new CartInput.Add("00112233-4455-6677-8899-aabbccddeeff","../x",1)).isInstanceOf(CartRequestException.class);
    }
    @Test void serverCookieIsRandomHashedHttpOnlyAndSeparateFromSession(){
        var req=new MockHttpServletRequest();var res=new MockHttpServletResponse();String hash=CartCookie.issue(req,res);
        var raw=res.getHeader("Set-Cookie");assertThat(raw).contains("HttpOnly","SameSite=Lax","Max-Age=604800","Path=/").doesNotContain(hash,"JSESSIONID","Secure");
        req.setCookies(new Cookie(CartCookie.NAME,raw.substring(raw.indexOf('=')+1,raw.indexOf(';'))));assertThat(CartCookie.readHash(req)).isEqualTo(hash);
        var second=new MockHttpServletResponse();assertThat(CartCookie.issue(req,second)).isNotEqualTo(hash);
        assertThat(new CartOwner(null,hash).toString()).doesNotContain(hash);
    }
    @Test void malformedDuplicateAndNoncanonicalCookiesAreIgnored(){
        var req=new MockHttpServletRequest();req.setCookies(new Cookie(CartCookie.NAME,"a".repeat(43)));assertThat(CartCookie.readHash(req)).isNull();
        req.setCookies(new Cookie(CartCookie.NAME,"A".repeat(43)),new Cookie(CartCookie.NAME,"A".repeat(43)));assertThat(CartCookie.readHash(req)).isNull();
        req.setCookies(new Cookie("JSESSIONID","A".repeat(43)));assertThat(CartCookie.readHash(req)).isNull();
    }
    @Test void tlsCookieIsSecureAndClearingDoesNotTouchSessionCookie(){
        var req=new MockHttpServletRequest();req.setSecure(true);var res=new MockHttpServletResponse();CartCookie.issue(req,res);assertThat(res.getHeader("Set-Cookie")).contains("Secure");
        var clear=new MockHttpServletResponse();CartCookie.clear(req,clear);assertThat(clear.getHeader("Set-Cookie")).contains("Max-Age=0").doesNotContain("JSESSIONID");
    }
}
