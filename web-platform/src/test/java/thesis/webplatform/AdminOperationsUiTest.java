package thesis.webplatform;

import java.util.*;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.*;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.*;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import thesis.webplatform.config.*;
import thesis.webplatform.media.*;
import thesis.webplatform.order.*;
import thesis.webplatform.statistics.*;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Actual MVC/Thymeleaf with synthetic services. No DB fixture lifecycle or mail/provider calls. */
@WebMvcTest(value={AdminAccountController.class,StatisticsController.class,OrderController.class,MediaController.class},properties="thesis.media.enabled=true")
@Import({SecurityConfig.class,PasswordConfig.class}) @ActiveProfiles("web-foundation-test")
class AdminOperationsUiTest {
 @Autowired MockMvc mvc; @Autowired ObjectMapper json;
 @MockitoBean UserDetailsService users; @MockitoBean AccountRepository repository; @MockitoBean CartLoginSuccessHandler login;
 @MockitoBean AdminAccountService accounts; @MockitoBean StatisticsService statistics; @MockitoBean OrderService orders; @MockitoBean CartService carts;
 @MockitoBean MediaService media; @MockitoBean MediaMetadataService metadata;
 final String target="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
 AccountPrincipal admin;
 AccountPrincipal principal(long id,Account.Role role,boolean forced){var p=mock(AccountPrincipal.class);var a=mock(Account.class);when(p.id()).thenReturn(id);when(p.role()).thenReturn(role);when(p.securityRevision()).thenReturn(1L);when(p.getUsername()).thenReturn("synthetic-admin@example.invalid");when(p.mustChangePassword()).thenReturn(forced);when(p.isCurrent(a)).thenReturn(true);doReturn(List.of(new SimpleGrantedAuthority("ROLE_"+role.name()))).when(p).getAuthorities();when(repository.findById(id)).thenReturn(Optional.of(a));return p;}
 @BeforeEach void fixture(){admin=principal(91,Account.Role.ADMIN,false);when(accounts.list(any(),any())).thenReturn(new AdminAccountService.Page(List.of(new AdminAccountService.UserView(target,"synthetic@example.invalid","Tên tổng hợp <script>literal</script>","MEMBER",false,true,false,9007199254740993L)),23,0,20));}
 String render(ResultActions action,String name) throws Exception {String body=action.andReturn().getResponse().getContentAsString();String output=System.getProperty("s06.renderDir");if(output!=null){Path dir=Path.of(output).toAbsolutePath().normalize();if(!dir.toString().contains("2026-10-26-M8-5-S06"))throw new IllegalArgumentException();Files.createDirectories(dir);String safe=body.replaceAll("((?:name=\"_csrf\"[^>]*value=\"|name=\"ops-csrf\"[^>]*content=\"))[^\"]*","$1fixture-csrf");safe=safe.replace("</body>","<p class=\"fixture-marker\" style=\"position:fixed;bottom:0;left:0;z-index:100;background:#dce9f4;color:#242b33;padding:4px;margin:0;font-size:12px\">Fixture · HTML Thymeleaf thực / services tổng hợp · không tài khoản live</p></body>");Files.writeString(dir.resolve(name+".html"),safe);}return body;}
 @Test void actualTemplatesRenderEscapedUsersAndAdminReadViews() throws Exception {
  assertThat(render(mvc.perform(get("/admin/users?keyword=synthetic&role=MEMBER&locked=false&verified=true").with(user(admin))).andExpect(status().isOk()),"users")).contains("&lt;script&gt;").doesNotContain("<script>literal");
  render(mvc.perform(get("/admin/statistics").with(user(admin))).andExpect(status().isOk()),"statistics");
  render(mvc.perform(get("/admin/payment-exceptions").with(user(admin))).andExpect(status().isOk()),"exceptions");
  when(accounts.list(any(),any())).thenReturn(new AdminAccountService.Page(List.of(new AdminAccountService.UserView(target,"synthetic@example.invalid","Tên tổng hợp <script>literal</script>","ADMIN",false,true,false,9007199254740994L)),23,0,20));
  render(mvc.perform(get("/admin/users?keyword=synthetic&role=MEMBER&locked=false&verified=true").with(user(admin))).andExpect(status().isOk()),"users-role-admin");
  when(accounts.list(any(),any())).thenReturn(new AdminAccountService.Page(List.of(new AdminAccountService.UserView(target,"synthetic@example.invalid","Tên tổng hợp <script>literal</script>","MEMBER",true,false,true,9007199254740994L)),23,0,20));
  render(mvc.perform(get("/admin/users?keyword=synthetic").with(user(admin))).andExpect(status().isOk()),"users-locked");
  when(accounts.list(any(),any())).thenReturn(new AdminAccountService.Page(List.of(),0,0,20));
  render(mvc.perform(get("/admin/users?keyword=synthetic").with(user(admin))).andExpect(status().isOk()),"users-empty");
  verifyNoInteractions(statistics,orders,carts,media);
 }
 @Test void adminErrorsKeepStatusesAndNeverEchoTemporaryPassword() throws Exception {
  when(accounts.create(any(),anyString(),anyString(),anyString(),anyString())).thenThrow(new AdminAccountException(409,"EMAIL_ALREADY_EXISTS","Email tổng hợp đã được đăng ký."));
  String body=render(mvc.perform(post("/admin/users").with(user(admin)).with(csrf()).param("email","synthetic@example.invalid").param("display_name","Tổng hợp").param("temporary_password","S06-synthetic-not-secret").param("role","MEMBER")).andExpect(status().isConflict()).andExpect(view().name("admin/error")),"error-409");assertThat(body).doesNotContain("S06-synthetic-not-secret");
  when(accounts.list(any(),any())).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("synthetic internal SQL not for UI"));
  assertThat(render(mvc.perform(get("/admin/users").with(user(admin))).andExpect(status().isServiceUnavailable()),"error-503")).doesNotContain("synthetic internal SQL");
 }
 @Test void exactRevisionAndSafeApiErrorsArePreserved() throws Exception {
  var result=new AdminAccountService.UserView(target,"synthetic@example.invalid","Tổng hợp","ADMIN",false,true,false,9007199254740994L);
  when(accounts.change(any(),eq(target),anyLong(),eq("ROLE"),eq("ADMIN"),anyString())).thenReturn(result);
  mvc.perform(patch("/api/admin/users/"+target+"/role").with(user(admin)).with(csrf()).contentType("application/json").content("{\"role\":\"ADMIN\",\"expected_security_revision\":9007199254740993}")).andExpect(status().isOk());
  verify(accounts).change(any(),eq(target),eq(9007199254740993L),eq("ROLE"),eq("ADMIN"),anyString());
  when(accounts.change(any(),eq(target),anyLong(),eq("LOCK"),isNull(),anyString())).thenThrow(new AdminAccountException(409,"LAST_USABLE_ADMIN","Không thể khóa quản trị viên cuối."));
  mvc.perform(post("/api/admin/users/"+target+"/lock").with(user(admin)).with(csrf()).contentType("application/json").content("{\"expected_security_revision\":9007199254740993}")).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("LAST_USABLE_ADMIN"));
 }
 @Test void permissionsCsrfAndForcedPasswordRemainEnforced() throws Exception {
  for(String path:List.of("/admin/users","/admin/statistics","/admin/payment-exceptions")){mvc.perform(get(path)).andExpect(status().isUnauthorized());mvc.perform(get(path).with(user(principal(92,Account.Role.MEMBER,false)))).andExpect(status().isForbidden());mvc.perform(get(path).servletPath(path).with(user(principal(93,Account.Role.ADMIN,true)))).andExpect(status().isForbidden());}
  mvc.perform(post("/api/admin/users").with(user(admin)).contentType("application/json").content("{}")).andExpect(status().isForbidden());verifyNoInteractions(accounts,statistics,orders,carts,media);
 }
 @Test void statisticsStrictRangeAndExceptionsDoNotDispatchOtherServices() throws Exception {
  mvc.perform(get("/api/admin/statistics?from=2026-10-26&to=2026-10-25").with(user(admin))).andExpect(status().isUnprocessableEntity());
  mvc.perform(get("/api/admin/statistics?from=2026-10-01&to=2026-10-26&owner=1").with(user(admin))).andExpect(status().isUnprocessableEntity());
  when(orders.exceptions(any(),eq(0),eq(20))).thenReturn(new OrderService.Exceptions(0,20,"1",List.of(new OrderService.ExceptionEntry(target,"REF_FIXTURE","9007199254740993","2026-10-26T01:30:00Z","DONE","Lý do tổng hợp"))));
  mvc.perform(get("/api/admin/payment-exceptions").with(user(admin))).andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].amount_vnd").value("9007199254740993")).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("recipient"))));verifyNoInteractions(statistics,carts,media);
 }
 @Test void mediaHtmlFailuresUseAdminErrorWhileApisRetainJson() throws Exception {
  doThrow(new org.springframework.dao.DataAccessResourceFailureException("synthetic path secret must not render")).when(metadata).authorize(any());
  String body=render(mvc.perform(get("/admin/media").with(user(admin))).andExpect(status().isServiceUnavailable()).andExpect(view().name("admin/error")),"media-error-503");
  assertThat(body).contains("Tải lại kho ảnh").doesNotContain("synthetic path secret");
  when(metadata.list(any(),anyInt(),anyInt())).thenThrow(new MediaException(503,"MEDIA_SERVICE_UNAVAILABLE"));
  mvc.perform(get("/api/admin/media").with(user(admin))).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("MEDIA_SERVICE_UNAVAILABLE"));
 }
 @Test void revisionConflictsAndApiCreateNeverEchoPassword() throws Exception {
  when(accounts.change(any(),eq(target),anyLong(),eq("ROLE"),eq("ADMIN"),anyString())).thenThrow(new AdminAccountException(409,"ACCOUNT_REVISION_CONFLICT","Dữ liệu tổng hợp đã đổi."));
  mvc.perform(patch("/api/admin/users/"+target+"/role").with(user(admin)).with(csrf()).contentType("application/json").content("{\"role\":\"ADMIN\",\"expected_security_revision\":9007199254740993}")).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("ACCOUNT_REVISION_CONFLICT"));
  when(accounts.create(any(),anyString(),anyString(),anyString(),anyString(),anyString())).thenThrow(new AccountInputException(Map.of("password","invalid")));
  mvc.perform(post("/api/admin/users").with(user(admin)).with(csrf()).contentType("application/json").content("{\"email\":\"synthetic@example.invalid\",\"display_name\":\"fixture\",\"temporary_password\":\"S06-synthetic-not-secret\",\"role\":\"MEMBER\"}")).andExpect(status().isUnprocessableEntity()).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("S06-synthetic-not-secret"))));
 }
}
