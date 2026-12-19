package thesis.webplatform;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.env.Environment;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import thesis.webplatform.account.*;

import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE, printOnlyOnFailure=false)
class AccountSecurityIT {
    private static final String PASSWORD="Test-password-🍚";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountService service;
    @Autowired AccountRepository accounts;
    @Autowired PasswordEncoder passwords;
    @Autowired Environment environment;
    @Autowired jakarta.servlet.ServletContext servletContext;
    @org.springframework.beans.factory.annotation.Value("${local.server.port}") int port;
    private final List<Long> fixtureIds=new ArrayList<>();
    private String member, secondMember, admin, secondAdmin, unverified;

    @BeforeEach void createTestAccountsOnlyInConfirmedTestDatabase() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        member=create(true,false,"MEMBER"); secondMember=create(true,false,"MEMBER");
        admin=create(true,false,"ADMIN"); secondAdmin=create(true,false,"ADMIN");
        unverified=create(false,false,"MEMBER");
    }
    @AfterEach void removeOnlyThisTestOwnSyntheticRows() {
        for (Long id : fixtureIds) {
            jdbc.update("DELETE FROM account_tokens WHERE account_id=?",id);
            jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",id);
            jdbc.update("DELETE FROM accounts WHERE id=?",id);
        }
        fixtureIds.clear();
    }
    private String create(boolean verified,boolean force,String role) {
        String email="w04-"+UUID.randomUUID()+"@example.invalid";
        service.register(email,"Tên kiểm thử 🍚",PASSWORD,PASSWORD);
        var account=accounts.findByEmailLogin(email).orElseThrow(); fixtureIds.add(account.getId());
        if (verified) jdbc.update("UPDATE accounts SET email_verified_at=UTC_TIMESTAMP(6), must_change_password=?, role=? WHERE id=?",force,role,account.getId());
        return email;
    }
    private MockHttpSession login(String email,String password) throws Exception {
        return (MockHttpSession) mvc.perform(post("/auth/login").servletPath("/auth/login").with(csrf())
                .param("email",email).param("password",password))
                .andExpect(status().isFound()).andExpect(redirectedUrl("/"))
                .andReturn().getRequest().getSession(false);
    }
    private AccountPrincipal principal(MockHttpSession session) {
        var context=(SecurityContext) session.getAttribute("SPRING_SECURITY_CONTEXT");
        return (AccountPrincipal) context.getAuthentication().getPrincipal();
    }
    private Account account(String email) { return accounts.findByEmailLogin(email).orElseThrow(); }
    private String hash(String email) { return account(email).getPasswordHash(); }
    private void deniedSession(MockHttpSession session) throws Exception {
        mvc.perform(get("/account/password").servletPath("/account/password").session(session))
                .andExpect(status().isUnauthorized());
        assertThat(session.isInvalid()).isTrue();
    }

    @Test void signupIsNormalizedMemberUnverifiedAndCannotSetRole() throws Exception {
        String email="W04-"+UUID.randomUUID()+"@Example.invalid";
        mvc.perform(post("/auth/register").with(csrf()).param("email","  "+email+"  ")
                .param("display_name","  Tên mới 🍚  ").param("password",PASSWORD).param("confirmation",PASSWORD))
                .andExpect(status().isOk()).andExpect(content().string(containsString("chưa được kích hoạt")));
        var created=account(email.toLowerCase(java.util.Locale.ROOT)); fixtureIds.add(created.getId());
        assertThat(created.getEmailDelivery()).isEqualTo(email);
        assertThat(created.getDisplayName()).isEqualTo("Tên mới 🍚");
        assertThat(created.getRole()).isEqualTo(Account.Role.MEMBER);
        assertThat(created.getEmailVerifiedAt()).isNull();
        assertThat(passwords.matches(PASSWORD,created.getPasswordHash())).isTrue();
        mvc.perform(post("/auth/register").with(csrf()).param("email",email).param("display_name","Tên")
                .param("password",PASSWORD).param("confirmation",PASSWORD)).andExpect(status().isUnprocessableEntity());
        long count=jdbc.queryForObject("SELECT COUNT(*) FROM accounts",Long.class);
        mvc.perform(post("/auth/register").with(csrf()).param("role","ADMIN").param("email","override@example.invalid")
                .param("display_name","Tên").param("password",PASSWORD).param("confirmation",PASSWORD))
                .andExpect(status().isUnprocessableEntity());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts",Long.class)).isEqualTo(count);
        mvc.perform(post("/auth/login").with(csrf()).param("email",email).param("password",PASSWORD))
                .andExpect(redirectedUrl("/auth/login?error"));
    }

    @Test void wrongPasswordUnverifiedLockedAndMissingUsersHaveSameSafeFailure() throws Exception {
        jdbc.update("UPDATE accounts SET locked=true WHERE email_login=?",admin);
        for (String email : new String[]{member,unverified,admin,"missing@example.invalid"}) {
            String value=email.equals(member) ? "wrong-password" : PASSWORD;
            var result=mvc.perform(post("/auth/login").with(csrf()).param("email",email).param("password",value))
                    .andExpect(status().isFound()).andExpect(redirectedUrl("/auth/login?error")).andReturn();
            var session=result.getRequest().getSession(false);
            assertThat(session==null || session.getAttribute("SPRING_SECURITY_CONTEXT")==null).isTrue();
        }
        mvc.perform(get("/auth/login?error")).andExpect(content().string(containsString("Không thể đăng nhập")));
    }

    @Test void successfulLoginRotatesSessionAndErasesCredentialWithoutRememberMe() throws Exception {
        var session=new MockHttpSession(); String before=session.getId();
        mvc.perform(post("/auth/login").servletPath("/auth/login").session(session).with(csrf())
                .param("email"," "+member.toUpperCase(java.util.Locale.ROOT)+" ").param("password",PASSWORD))
                .andExpect(status().isFound()).andExpect(redirectedUrl("/"));
        assertThat(session.getId().equals(before)).isFalse();
        assertThat(principal(session).getPassword()==null).isTrue();
        assertThat(environment.getProperty("server.servlet.session.timeout")).isEqualTo("30m");
        assertThat(servletContext.getSessionTimeout()).isEqualTo(30);
        mvc.perform(get("/account/password").servletPath("/account/password").session(session))
                .andExpect(status().isOk()).andExpect(content().string(containsString("name=\"_csrf\"")));
        mvc.perform(post("/auth/logout").with(csrf()).session(session))
                .andExpect(redirectedUrl("/auth/login?logout"))
                .andExpect(cookie().maxAge("JSESSIONID",0))
                .andExpect(cookie().doesNotExist("remember-me"));
        assertThat(session.isInvalid()).isTrue();
        mvc.perform(get("/account/password")).andExpect(status().isUnauthorized());
    }

    @Test void csrfIsRequiredOnEveryAccountMutationAndGetCannotLogout() throws Exception {
        for (String path : new String[]{"/auth/register","/auth/login","/auth/logout","/auth/password/change"}) {
            mvc.perform(post(path)).andExpect(status().isForbidden());
        }
        var session=login(member,PASSWORD);
        mvc.perform(get("/auth/logout").session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/account/password").servletPath("/account/password").session(session)).andExpect(status().isOk());
    }

    @Test void forcedFirstLoginCanOnlyChangePasswordOrLogoutThenMustLoginAgain() throws Exception {
        jdbc.update("UPDATE accounts SET must_change_password=true WHERE email_login=?",admin);
        var session=(MockHttpSession)mvc.perform(post("/auth/login").with(csrf()).param("email",admin).param("password",PASSWORD))
                .andExpect(redirectedUrl("/account/password")).andReturn().getRequest().getSession(false);
        mvc.perform(get("/").session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/auth/register").servletPath("/auth/register").session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/account/password").servletPath("/account/password").session(session)).andExpect(status().isOk());
        mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").with(csrf()).session(session)
                .param("current_password",PASSWORD).param("new_password","New-password-🍚").param("confirmation","New-password-🍚"))
                .andExpect(redirectedUrl("/auth/login?changed"));
        assertThat(session.isInvalid()).isTrue();
        assertThat(account(admin).isMustChangePassword()).isFalse();
        var next=login(admin,"New-password-🍚");
        mvc.perform(get("/").session(next)).andExpect(status().isOk());
        assertThat(principal(next).getAuthorities().stream().anyMatch(a->a.getAuthority().equals("ROLE_ADMIN"))).isTrue();
    }

    @Test void passwordChangeUsesPrincipalAndRevokesParallelSessions() throws Exception {
        var first=login(member,PASSWORD); var parallel=login(member,PASSWORD);
        String previous=hash(member), other=hash(secondMember);
        mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").session(first).with(csrf())
                .param("owner_id",account(secondMember).getPublicId()).param("current_password",PASSWORD)
                .param("new_password","new-password").param("confirmation","new-password"))
                .andExpect(status().isUnprocessableEntity());
        assertThat(hash(member).equals(previous)).isTrue(); assertThat(hash(secondMember).equals(other)).isTrue();
        mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").session(first).with(csrf())
                .param("current_password",PASSWORD).param("new_password","🍚".repeat(128)).param("confirmation","🍚".repeat(128)))
                .andExpect(redirectedUrl("/auth/login?changed"));
        assertThat(first.isInvalid()).isTrue(); deniedSession(parallel);
        assertThat(account(member).getSecurityRevision()).isEqualTo(1);
        assertThat(passwords.matches("🍚".repeat(128),hash(member))).isTrue();
        assertThat(hash(secondMember).equals(other)).isTrue();
        login(member,"🍚".repeat(128));
    }

    @Test void wrongCurrentPasswordDoesNotChangeHashRevisionOrAnotherOwner() throws Exception {
        var session=login(member,PASSWORD); String before=hash(member), other=hash(secondMember);
        mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").session(session).with(csrf())
                .param("current_password","wrong-password").param("new_password","new-password").param("confirmation","new-password"))
                .andExpect(status().isUnprocessableEntity());
        assertThat(hash(member).equals(before)).isTrue(); assertThat(account(member).getSecurityRevision()).isZero();
        assertThat(hash(secondMember).equals(other)).isTrue();
    }

    @Test void databaseRoleLockVerificationAndRevisionChangesInvalidateCachedSession() throws Exception {
        var session=login(member,PASSWORD);
        jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE email_login=?",member); deniedSession(session);
        session=login(member,PASSWORD);
        jdbc.update("UPDATE accounts SET role='ADMIN' WHERE email_login=?",member); deniedSession(session);
        session=login(member,PASSWORD);
        jdbc.update("UPDATE accounts SET locked=true WHERE email_login=?",member); deniedSession(session);
        jdbc.update("UPDATE accounts SET locked=false WHERE email_login=?",member);
        session=login(member,PASSWORD);
        jdbc.update("UPDATE accounts SET email_verified_at=NULL WHERE email_login=?",member); deniedSession(session);
    }

    @Test void twoPasswordChangesUsingSameRevisionCommitExactlyOne() throws Exception {
        var owner=principal(login(member,PASSWORD)); var start=new CountDownLatch(1);
        var executor=Executors.newFixedThreadPool(2);
        try {
            var results=new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (String value : new String[]{"new-password-A","new-password-B"}) {
                results.add(executor.submit((Callable<Boolean>)()->{
                    if (!start.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("Test barrier timeout");
                    try { service.changePassword(owner,PASSWORD,value,value); return true; }
                    catch (BadCredentialsException expected) { return false; }
                }));
            }
            start.countDown(); int successes=0;
            for (var result:results) if (result.get(15,TimeUnit.SECONDS)) successes++;
            assertThat(successes).isEqualTo(1);
            assertThat(account(member).getSecurityRevision()).isEqualTo(1);
            String stored=hash(member);
            assertThat(passwords.matches("new-password-A",stored)^passwords.matches("new-password-B",stored)).isTrue();
        } finally { executor.shutdownNow(); }
    }

    @Test void concurrentRegistrationCannotCreateDuplicateNormalizedEmail() throws Exception {
        String email="race-"+UUID.randomUUID()+"@example.invalid";
        var start=new CountDownLatch(1); var executor=Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> signup=()->{
                if (!start.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("Test barrier timeout");
                try { service.register(email,"Tên",PASSWORD,PASSWORD); return true; }
                catch (AccountInputException | DataIntegrityViolationException expected) { return false; }
            };
            var first=executor.submit(signup); var second=executor.submit(signup); start.countDown();
            int successes=(first.get(15,TimeUnit.SECONDS)?1:0)+(second.get(15,TimeUnit.SECONDS)?1:0);
            assertThat(successes).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE email_login=?",Integer.class,email)).isEqualTo(1);
        } finally {
            accounts.findByEmailLogin(email).ifPresent(a->fixtureIds.add(a.getId()));
            executor.shutdownNow();
        }
    }

    @Test void realHttpContainerRotatesCookieAndRejectsItAfterPasswordChange() throws Exception {
        var cookies=new java.net.CookieManager(null,java.net.CookiePolicy.ACCEPT_ALL);
        var client=java.net.http.HttpClient.newBuilder().cookieHandler(cookies)
                .connectTimeout(java.time.Duration.ofSeconds(5)).build();
        String base="http://127.0.0.1:"+port;
        var loginPage=client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/auth/login")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(loginPage.statusCode()).isEqualTo(200);
        String before=sessionCookie(cookies);
        var login=client.send(formRequest(base+"/auth/login",java.util.Map.of("email",member,"password",PASSWORD,"_csrf",csrfValue(loginPage.body()))),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(login.statusCode()).isEqualTo(302);
        String authenticated=sessionCookie(cookies);
        assertThat(authenticated.equals(before)).isFalse();
        var passwordPage=client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/account/password")).GET().build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(passwordPage.statusCode()).isEqualTo(200);
        var changed=client.send(formRequest(base+"/auth/password/change",java.util.Map.of("current_password",PASSWORD,
                "new_password","New-native-password","confirmation","New-native-password","_csrf",csrfValue(passwordPage.body()))),
                java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(changed.statusCode()).isEqualTo(302);
        var replay=java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base+"/account/password"))
                .header("Cookie","JSESSIONID="+authenticated).GET().build(),java.net.http.HttpResponse.BodyHandlers.discarding());
        assertThat(replay.statusCode()).isEqualTo(401);
        assertThat(passwords.matches("New-native-password",hash(member))).isTrue();
    }

    private String sessionCookie(java.net.CookieManager cookies) {
        return cookies.getCookieStore().getCookies().stream().filter(c->c.getName().equals("JSESSIONID"))
                .map(java.net.HttpCookie::getValue).findFirst().orElseThrow();
    }
    private String csrfValue(String html) {
        var matcher=java.util.regex.Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(html);
        assertThat(matcher.find()).isTrue();
        return matcher.group(1);
    }
    private java.net.http.HttpRequest formRequest(String url,java.util.Map<String,String> fields) {
        String body=fields.entrySet().stream().map(e->java.net.URLEncoder.encode(e.getKey(),java.nio.charset.StandardCharsets.UTF_8)+"="
                +java.net.URLEncoder.encode(e.getValue(),java.nio.charset.StandardCharsets.UTF_8)).collect(java.util.stream.Collectors.joining("&"));
        return java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(10))
                .header("Content-Type","application/x-www-form-urlencoded").POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();
    }
}
