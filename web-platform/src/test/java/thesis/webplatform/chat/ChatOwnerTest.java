package thesis.webplatform.chat;

import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import thesis.webplatform.account.AccountPrincipal;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatOwnerTest {
    @Test void guestOwnerIsServerNonceHashAndReadDoesNotCreateASession() {
        var request=new MockHttpServletRequest();
        assertThatThrownBy(()->ChatOwner.from(null,request,false)).isInstanceOf(ChatRequestException.class);
        assertThat(request.getSession(false)).isNull();
        var owner=ChatOwner.from(null,request,true);
        assertThat(owner.guestHash()).matches("[0-9a-f]{64}");
        assertThat(ChatOwner.from(null,request,false)).isEqualTo(owner);
        var session=request.getSession(false);
        var names=session.getAttributeNames();assertThat(names.hasMoreElements()).isTrue();
        var nonce=(String)session.getAttribute(names.nextElement());
        assertThat(nonce).matches("[0-9a-f]{64}").isNotEqualTo(owner.guestHash()).isNotEqualTo(session.getId());
        assertThat(owner.toString()).doesNotContain(nonce,owner.guestHash(),session.getId());
        session.invalidate();request.setSession(new MockHttpSession());
        assertThat(ChatOwner.from(null,request,true)).isNotEqualTo(owner);
    }
    @Test void loginNeverAdoptsGuestOwnershipAndMalformedOwnersAreRejected() {
        var request=new MockHttpServletRequest();var guest=ChatOwner.from(null,request,true);
        var principal=mock(AccountPrincipal.class);
        var member=ChatOwner.from(principal,request,false);
        assertThat(member.account()).isSameAs(principal);assertThat(member.guestHash()).isNull();
        assertThat(member).isNotEqualTo(guest);
        assertThatThrownBy(()->new ChatOwner(null,null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new ChatOwner(principal,guest.guestHash())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new ChatOwner(null,"x".repeat(64))).isInstanceOf(IllegalArgumentException.class);
        var corrupted=new MockHttpServletRequest();corrupted.getSession().setAttribute(ChatOwner.class.getName()+".guestNonce","browser-supplied-value");
        assertThatThrownBy(()->ChatOwner.from(null,corrupted,true)).isInstanceOf(ChatRequestException.class);
    }
    @Test void simultaneousGuestRequestsInTheSameSessionUseOneNonce() throws Exception {
        var session=new MockHttpSession();var a=new MockHttpServletRequest();var b=new MockHttpServletRequest();a.setSession(session);b.setSession(session);
        var pool=Executors.newFixedThreadPool(2);var ready=new CyclicBarrier(2);
        try {
            var first=pool.submit(()->{ready.await(5,TimeUnit.SECONDS);return ChatOwner.from(null,a,true);});
            var second=pool.submit(()->{ready.await(5,TimeUnit.SECONDS);return ChatOwner.from(null,b,true);});
            assertThat(first.get(5,TimeUnit.SECONDS)).isEqualTo(second.get(5,TimeUnit.SECONDS));
        } finally {pool.shutdownNow();}
    }
}
