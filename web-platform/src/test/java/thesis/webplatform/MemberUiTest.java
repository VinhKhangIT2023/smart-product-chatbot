package thesis.webplatform;

import java.util.*;
import java.time.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import thesis.webplatform.account.*;
import thesis.webplatform.chat.*;
import thesis.webplatform.config.*;
import thesis.webplatform.mail.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Actual MVC/Thymeleaf/security, synthetic services/principals. Never connects to SQL or sends mail/AI. */
@WebMvcTest({AccountController.class,EmailController.class,ConversationHistoryController.class,ChatController.class})
@Import({SecurityConfig.class,PasswordConfig.class})
@ActiveProfiles("web-foundation-test")
class MemberUiTest {
    @Autowired MockMvc mvc;
    @MockitoBean AccountService accountsService;
    @MockitoBean AccountRepository accounts;
    @MockitoBean UserDetailsService users;
    @MockitoBean thesis.webplatform.cart.CartLoginSuccessHandler login;
    @MockitoBean EmailService email;
    @MockitoBean GuestMailThrottle throttle;
    @MockitoBean ConversationHistoryService history;
    @MockitoBean ConversationService conversations;
    @MockitoBean ChatCoordinator coordinator;
    @MockitoBean ChatReadService reads;
    @MockitoBean ProductFeedbackService feedback;
    @MockitoBean JdbcTemplate jdbc;
    final String id="11111111-1111-4111-8111-111111111111",turn="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
    AccountPrincipal principal(long id,boolean forced) {
        var p=mock(AccountPrincipal.class);var a=mock(Account.class);when(p.id()).thenReturn(id);when(p.securityRevision()).thenReturn(1L);when(p.getUsername()).thenReturn("fixture");when(p.mustChangePassword()).thenReturn(forced);when(p.isCurrent(a)).thenReturn(true);doReturn(List.of(new SimpleGrantedAuthority("ROLE_MEMBER"))).when(p).getAuthorities();when(accounts.findById(id)).thenReturn(Optional.of(a));return p;
    }
    String html(ResultActions action,String label) throws Exception {
        String html=action.andReturn().getResponse().getContentAsString();String output=System.getProperty("s03.renderDir");
        if(output!=null){Path dir=Path.of(output).toAbsolutePath().normalize();if(!dir.endsWith(Path.of("2026-10-26-M8-5-S03/browser-fixtures")))throw new IllegalArgumentException("Unsafe render directory");Files.createDirectories(dir);
            String safe=html.replaceAll("(name=\"_csrf\"[^>]*value=\")[^\"]*","$1fixture-csrf");
            safe=safe.replace("</body>","<p style=\"position:fixed;bottom:0;left:0;z-index:90;background:#dce9f4;color:#242b33;margin:0;padding:4px 8px;font-size:12px\">Fixture · HTML Thymeleaf thực / services giả lập · không dữ liệu tài khoản live</p></body>");
            Files.writeString(dir.resolve(label+".html"),safe);
        }return html;
    }
    @Test void publicFormsRenderLabelsAndNoAssistantBesideCredentials() throws Exception {
        for(var row:Map.of("login","/auth/login","register","/auth/register","forgot","/auth/password/forgot","resend","/auth/email/resend-verification").entrySet()) {
            String body=html(mvc.perform(get(row.getValue())).andExpect(status().isOk()),row.getKey());
            assertThat(body).contains("auth-card","name=\"_csrf\"","for=\"email\"").doesNotContain("id=\"chat-app\"");
        }
        mvc.perform(get("/auth/login").param("next","//evil.test")).andExpect(status().isOk()).andExpect(model().attributeDoesNotExist("password"));
        mvc.perform(get("/account/conversations?page=2")).andExpect(status().isUnauthorized());
        verifyNoInteractions(accountsService);
    }
    @Test void registrationKeepsOnlyBoundedSafeFieldsAndTargetsFirstError() throws Exception {
        doThrow(new AccountInputException(new LinkedHashMap<>(Map.of("email","Email sai","password","Mật khẩu sai")))).when(accountsService).register(anyString(),anyString(),anyString(),anyString());
        String body=html(mvc.perform(post("/auth/register").with(csrf()).param("email","invalid<email>").param("display_name","Tên <script>text</script>").param("password","private-password").param("confirmation","other-password")).andExpect(status().isUnprocessableEntity()),"register-error");
        assertThat(body).contains("value=\"invalid&lt;email&gt;\"","Tên &lt;script&gt;text&lt;/script&gt;","aria-invalid=\"true\"","autofocus").doesNotContain("private-password","other-password","<script>text</script>");
        mvc.perform(post("/auth/register").with(csrf()).param("role","ADMIN")).andExpect(status().isUnprocessableEntity());
    }
    @Test void registeredIsUnverifiedAcceptedAndConflictIsNotSuccess() throws Exception {
        String body=html(mvc.perform(post("/auth/register").with(csrf()).param("email","fixture@example.invalid").param("display_name","Fixture").param("password","fixture-pass").param("confirmation","fixture-pass")).andExpect(status().isOk()),"registered");
        assertThat(body).contains("chưa được kích hoạt","chưa bảo đảm thư đã đến").doesNotContain("fixture-pass");
        doThrow(new org.springframework.dao.DataIntegrityViolationException("synthetic")).when(accountsService).register(any(),any(),any(),any());mvc.perform(post("/auth/register").with(csrf())).andExpect(status().isConflict());
    }
    @Test void passwordErrorsUseCorrectFieldsAndForcedPageHasOnlyAllowedNavigation() throws Exception {
        var p=principal(9,true);
        String body=html(mvc.perform(get("/account/password").servletPath("/account/password").with(user(p))).andExpect(status().isOk()),"password-forced");
        assertThat(body).contains("mật khẩu tạm","/js/account.js").doesNotContain("role-sidebar","href=\"/products\"","href=\"/chat\"");
        mvc.perform(get("/js/account.js").servletPath("/js/account.js").with(user(p))).andExpect(status().isOk());mvc.perform(get("/js/chat.js").servletPath("/js/chat.js").with(user(p))).andExpect(status().isForbidden());
        doThrow(new AccountInputException(Map.of("password","Mật khẩu mới sai"))).when(accountsService).changePassword(eq(p),any(),any(),any());
        body=html(mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").with(user(p)).with(csrf()).param("current_password","old-private").param("new_password","new-private").param("confirmation","new-private")).andExpect(status().isUnprocessableEntity()),"password-error");
        assertThat(body).contains("Mật khẩu mới sai","name=\"new_password\"").doesNotContain("old-private","new-private");
        html(mvc.perform(get("/account/password").with(user(principal(10,false)))).andExpect(status().isOk()),"password");
    }
    @Test void passwordSuccessInvalidatesSessionAndPreservesOnlySafeReturnTarget() throws Exception {
        var session=new MockHttpSession();var request=new org.springframework.mock.web.MockHttpServletRequest();request.setSession(session);AccountNavigation.remember(request,"/account/conversations?page=2");
        mvc.perform(post("/auth/password/change").with(user(principal(9,false))).session(session).with(csrf())).andExpect(status().isFound()).andExpect(redirectedUrl("/auth/login?changed&next=%2Faccount%2Fconversations%3Fpage%3D2"));assertThat(session.isInvalid()).isTrue();
    }
    @Test void mailRequestShowsAcceptedThrottleAndSafeErrorWithoutSending() throws Exception {
        when(throttle.allow(any())).thenReturn(true);
        String body=html(mvc.perform(post("/auth/password/forgot").with(csrf()).param("email","fixture@example.invalid")).andExpect(status().isOk()),"email-accepted");assertThat(body).contains("Nếu tài khoản đủ điều kiện","không bảo đảm thư đã đến");
        when(throttle.allow(any())).thenReturn(false);html(mvc.perform(post("/auth/password/forgot").with(csrf()).param("email","fixture@example.invalid")).andExpect(status().isTooManyRequests()),"email-throttled");
        verify(email,times(1)).request("fixture@example.invalid",TokenPurpose.RESET_PASSWORD);
    }
    @Test void tokenGetNeverConsumesAndResetErrorsNeverEchoPassword() throws Exception {
        when(email.isValid("fixture-token",TokenPurpose.VERIFY_EMAIL)).thenReturn(true);html(mvc.perform(get("/auth/email/verify?token=fixture-token")).andExpect(status().isOk()),"verify-valid");verify(email,never()).verify(any());
        html(mvc.perform(get("/auth/password/reset")).andExpect(status().isUnprocessableEntity()),"token-invalid");
        when(email.isValid("fixture-token",TokenPurpose.RESET_PASSWORD)).thenReturn(true);doThrow(new AccountInputException(Map.of("password","Mật khẩu mới sai"))).when(email).reset(eq("fixture-token"),any(),any());
        String body=html(mvc.perform(post("/auth/password/reset").with(csrf()).param("token","fixture-token").param("new_password","must-not-echo").param("confirmation","must-not-echo")).andExpect(status().isUnprocessableEntity()),"reset-error");assertThat(body).contains("Mật khẩu mới sai").doesNotContain("must-not-echo");
        html(mvc.perform(get("/auth/password/reset?token=fixture-token")).andExpect(status().isOk()),"reset-valid");
        body=html(mvc.perform(post("/auth/email/verify").with(csrf()).param("token","fixture-token")).andExpect(status().isOk()),"verify-done");assertThat(body).contains("Đã xác minh email").doesNotContain("name=\"token\"");
    }
    ConversationHistoryService.Page page(int page) {
        var items=new ArrayList<ConversationHistoryService.Item>();for(int i=0;i<(page==0?20:3);i++)items.add(new ConversationHistoryService.Item(i==0?id:UUID.nameUUIDFromBytes((page+":"+i).getBytes()).toString(),List.of("ACTIVE","REPLACED","CONTEXT_LOST").get(i%3),i==0?"23":String.valueOf(i),LocalDateTime.of(2026,10,24,1,30).minusDays(i)));
        return new ConversationHistoryService.Page(items,page,"23",page==0);
    }
    @Test void historyShowsOwnedDatesStatesPagingAndExplicitEmptyVersusError() throws Exception {
        var p=principal(9,false);when(history.list(any(),anyInt())).thenAnswer(call->page(call.getArgument(1)));
        String body=html(mvc.perform(get("/account/conversations?page=0").with(user(p))).andExpect(status().isOk()),"history");
        assertThat(body).contains("08:30 24/10/2026","20","23 cuộc tư vấn","history_page=0","Đã có cuộc thay thế","Cần bắt đầu lại");
        html(mvc.perform(get("/account/conversations?page=1").with(user(p))).andExpect(status().isOk()),"history-page1");
        when(history.list(any(),eq(0))).thenReturn(new ConversationHistoryService.Page(List.of(),0,"0",false));body=html(mvc.perform(get("/account/conversations").with(user(p))).andExpect(status().isOk()),"history-empty");assertThat(body).contains("Chưa có cuộc tư vấn");
        when(history.list(any(),eq(2))).thenReturn(new ConversationHistoryService.Page(List.of(),2,"23",false));body=html(mvc.perform(get("/account/conversations?page=2").with(user(p))).andExpect(status().isOk()),"history-outside");assertThat(body).contains("Trang này không có cuộc tư vấn");
        when(history.list(any(),eq(0))).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("synthetic-private-detail"));body=html(mvc.perform(get("/account/conversations").with(user(p))).andExpect(status().isServiceUnavailable()),"history-error");assertThat(body).contains("Chưa thể đọc lịch sử").doesNotContain("synthetic-private-detail","Chưa có cuộc tư vấn");
        mvc.perform(get("/account/conversations?page=-1").with(user(p))).andExpect(status().isUnprocessableEntity());
    }
    @Test void fullConversationRemembersPageByOwnerAndNeverCreatesOrDispatches() throws Exception {
        var p=principal(9,false);var session=new MockHttpSession();
        String body=html(mvc.perform(get("/chat?conversation_id="+id+"&history_page=2").session(session).with(user(p))).andExpect(status().isOk()),"chat-history");assertThat(body).contains("href=\"/account/conversations?page=2\"");
        mvc.perform(get("/chat?conversation_id="+id).session(session).with(user(p))).andExpect(model().attribute("historyPage",2));
        html(mvc.perform(get("/chat?conversation_id="+id+"&history_page=1").session(session).with(user(p))).andExpect(status().isOk()),"chat-history-page1");
        body=html(mvc.perform(get("/chat?conversation_id="+id).session(session).with(user(principal(10,false)))).andExpect(status().isOk()),"chat-other-owner");assertThat(body).doesNotContain("href=\"/account/conversations?page=2\"");
        verifyNoInteractions(conversations,coordinator,reads,feedback);
    }
    @Test void feedbackRetainsCsrfStrictBooleanAndTargetIds() throws Exception {
        var p=principal(9,false);String route="/api/chat/conversations/"+id+"/turns/"+turn+"/feedback/SYNTHETIC";
        mvc.perform(put(route).with(user(p)).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isForbidden());
        mvc.perform(put(route).with(user(p)).with(csrf()).contentType("application/json").content("{\"suitable\":\"true\"}")).andExpect(status().isUnprocessableEntity());
        when(feedback.save(any(),eq(id),eq(turn),eq("SYNTHETIC"),eq(true))).thenReturn(new ProductFeedbackService.Feedback("SYNTHETIC",true,LocalDateTime.of(2026,10,24,0,0)));
        mvc.perform(put(route).with(user(p)).with(csrf()).contentType("application/json").content("{\"suitable\":true}")).andExpect(status().isOk()).andExpect(jsonPath("$.data.suitable").value(true));
        verify(feedback,times(1)).save(any(),eq(id),eq(turn),eq("SYNTHETIC"),eq(true));
    }
}
