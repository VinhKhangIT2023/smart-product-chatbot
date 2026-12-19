package thesis.webplatform;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import thesis.webplatform.account.*;
import thesis.webplatform.chat.*;
import thesis.webplatform.config.*;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real HttpSession/CSRF/filter behavior, synthetic principals; no DB or provider. */
@WebMvcTest(ChatUiController.class)
@Import({SecurityConfig.class,PasswordConfig.class})
@ActiveProfiles("web-foundation-test")
class ChatUiStateTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoBean ConversationService conversations;
    @MockitoBean UserDetailsService users;
    @MockitoBean AccountRepository accounts;
    @MockitoBean thesis.webplatform.cart.CartLoginSuccessHandler login;
    final String tab=UUID.randomUUID().toString(),id=UUID.randomUUID().toString(),pending=UUID.randomUUID().toString();
    String url(){return "/api/chat/ui-state?tab="+tab;}
    JsonNode read(MockHttpSession session) throws Exception {return json.readTree(mvc.perform(get(url()).session(session)).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse().getContentAsString()).path("data");}
    String body(JsonNode state,String conversation,String draft,String pending) {return json.writeValueAsString(Map.of("scope",state.path("scope").asString(),"revision",state.path("revision").longValue(),"conversation_id",conversation,"draft",draft,"pending_id",pending,"active",true,"clear",false));}
    ResultActions save(MockHttpSession session,String body) throws Exception {return mvc.perform(put(url()).session(session).with(csrf()).contentType("application/json").content(body));}
    AccountPrincipal principal(long id,long revision,boolean forced) {
        var p=mock(AccountPrincipal.class);var account=mock(Account.class);
        when(p.id()).thenReturn(id);when(p.securityRevision()).thenReturn(revision);when(p.getUsername()).thenReturn("synthetic");when(p.mustChangePassword()).thenReturn(forced);
        doReturn(List.of(new SimpleGrantedAuthority("ROLE_MEMBER"))).when(p).getAuthorities();when(p.isCurrent(account)).thenReturn(true);when(accounts.findById(id)).thenReturn(Optional.of(account));return p;
    }
    @Test void draftReloadAndTabsStaySeparateWithoutCreatingChat() throws Exception {
        var session=new MockHttpSession();var state=read(session);
        save(session,body(state,"","Bản nháp 🍚","")).andExpect(status().isOk());
        assertThat(read(session).path("entries").path("new").path("draft").asString()).isEqualTo("Bản nháp 🍚");
        mvc.perform(get("/api/chat/ui-state?tab="+UUID.randomUUID()).session(session)).andExpect(jsonPath("$.data.entries").isEmpty());
        assertThat(read(new MockHttpSession()).path("entries").isEmpty()).isTrue();verifyNoInteractions(conversations);
    }
    @Test void sameTurnRecoveryAndPerConversationDraftsNeverDispatch() throws Exception {
        var session=new MockHttpSession();var request=new org.springframework.mock.web.MockHttpServletRequest();request.setSession(session);ChatOwner.from(null,request,true);
        var state=read(session);save(session,body(state,id,"Đang chờ",pending)).andExpect(status().isOk());
        var first=read(session);assertThat(first.path("active_conversation_id").asString()).isEqualTo(id);
        String second=UUID.randomUUID().toString();save(session,body(first,second,"Cuộc khác","")).andExpect(status().isOk());
        var entries=read(session).path("entries");assertThat(entries.path(id).path("pending_id").asString()).isEqualTo(pending);
        assertThat(entries.path(id).path("draft").asString()).isEqualTo("Đang chờ");verify(conversations).read(any(),eq(id));verify(conversations).read(any(),eq(second));verifyNoMoreInteractions(conversations);
    }
    @Test void loginAndAccountOrRevisionChangesDiscardOldDraftsAndFenceLateWrites() throws Exception {
        var session=new MockHttpSession();var guest=read(session);save(session,body(guest,"","guest private","")).andExpect(status().isOk());
        mvc.perform(get(url()).session(session).with(user(principal(11,1,false)))).andExpect(jsonPath("$.data.entries").isEmpty());
        save(session,body(guest,"","late guest","")).andExpect(status().isConflict());
        var member=read(session);save(session,body(member,"","member private","")).andExpect(status().isOk());
        mvc.perform(get(url()).session(session).with(user(principal(12,1,false)))).andExpect(jsonPath("$.data.entries").isEmpty());
        mvc.perform(get(url()).session(session).with(user(principal(12,2,false)))).andExpect(jsonPath("$.data.entries").isEmpty());
    }
    @Test void outOfOrderWritesCannotOverwriteNewerDraft() throws Exception {
        var session=new MockHttpSession();var state=read(session);
        save(session,body(state,"","newer","")).andExpect(status().isOk());
        save(session,body(state,"","older","")).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CHAT_UI_CHANGED"));
        assertThat(read(session).path("entries").path("new").path("draft").asString()).isEqualTo("newer");
    }
    @Test void csrfForcedPasswordAndDefaultDenyRemainEffective() throws Exception {
        var session=new MockHttpSession();var state=read(session);
        mvc.perform(put(url()).session(session).contentType("application/json").content(body(state,"","x",""))).andExpect(status().isForbidden());
        mvc.perform(get(url()).servletPath("/api/chat/ui-state").session(session).with(user(principal(11,1,true)))).andExpect(status().isForbidden());
        mvc.perform(post(url()).session(session).with(csrf())).andExpect(status().isForbidden());
    }
    @Test void strictInputLimitsRejectMalformedAndOversizedDrafts() throws Exception {
        var session=new MockHttpSession();var state=read(session);
        save(session,body(state,"","🍚".repeat(2000),"")).andExpect(status().isOk());state=read(session);
        save(session,body(state,"","🍚".repeat(2001),"")).andExpect(status().isUnprocessableEntity());
        save(session,body(state,"","x",pending)).andExpect(status().isUnprocessableEntity());
        save(session,body(state,"","x","")+"{}").andExpect(status().isUnprocessableEntity());
        save(session,"x".repeat(32769)).andExpect(status().is(413));
        mvc.perform(get("/api/chat/ui-state?tab=invalid").session(session)).andExpect(status().isUnprocessableEntity());
    }
    @Test void ownerCheckFailureCannotStoreForeignConversation() throws Exception {
        var session=new MockHttpSession();var request=new org.springframework.mock.web.MockHttpServletRequest();request.setSession(session);ChatOwner.from(null,request,true);
        var state=read(session);when(conversations.read(any(),eq(id))).thenThrow(new ChatRequestException(404,"CHAT_NOT_FOUND","Không tìm thấy."));
        save(session,body(state,id,"foreign","")).andExpect(status().isNotFound());assertThat(read(session).path("entries").isEmpty()).isTrue();
    }
    @Test void boundedSessionStateDoesNotEvictPendingOrDrafts() throws Exception {
        var session=new MockHttpSession();read(session);
        for(int i=0;i<7;i++)mvc.perform(get("/api/chat/ui-state?tab="+UUID.randomUUID()).session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/chat/ui-state?tab="+UUID.randomUUID()).session(session)).andExpect(status().isConflict());
    }
    @Test void retainedPendingDraftsAreNotEvictedAtConversationLimit() throws Exception {
        var session=new MockHttpSession();var request=new org.springframework.mock.web.MockHttpServletRequest();request.setSession(session);ChatOwner.from(null,request,true);
        for(int i=0;i<8;i++)save(session,body(read(session),UUID.randomUUID().toString(),"pending draft",pending)).andExpect(status().isOk());
        save(session,body(read(session),UUID.randomUUID().toString(),"ninth",pending)).andExpect(status().isConflict());
        assertThat(read(session).path("entries").size()).isEqualTo(8);
    }
    @Test void lateGuestRequestCannotResetStateAfterLogin() throws Exception {
        var session=new MockHttpSession();var guest=read(session);
        var member=principal(11,1,false);
        var context=org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(member,null,member.getAuthorities()));
        session.setAttribute(org.springframework.security.web.context.HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,context);
        var request=new org.springframework.mock.web.MockHttpServletRequest();request.setSession(session);
        var direct=new ChatUiController(conversations);
        var active=direct.get(member,tab,request);
        assertThatThrownBy(()->direct.get(null,tab,request)).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.status()).isEqualTo(409));
        assertThat(direct.get(member,tab,request).getBody()).containsKey("data");
        assertThat(active.getBody().toString()).doesNotContain("member:");
    }
}
