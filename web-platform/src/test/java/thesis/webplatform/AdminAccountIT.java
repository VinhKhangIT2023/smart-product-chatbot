package thesis.webplatform;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.account.*;
import thesis.webplatform.mail.*;
import static org.assertj.core.api.Assertions.*;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class AdminAccountIT {
    @Autowired AdminAccountService admin;
    @Autowired AccountService memberService;
    @Autowired AccountRepository accounts;
    @Autowired EmailService email;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired PasswordEncoder passwords;
    @Autowired PlatformTransactionManager transactions;
    @Autowired tools.jackson.databind.ObjectMapper json;
    static final String PASSWORD="Synthetic-admin-🍚";
    final List<Long> fixtures=new ArrayList<>();
    Account first,second,member,unverified;
    @BeforeEach void isolatedFixtures(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        first=fixture("ADMIN",true,false,false);second=fixture("ADMIN",true,false,false);
        member=fixture("MEMBER",true,false,false);unverified=fixture("ADMIN",false,false,true);
    }
    @AfterEach void cleanupOwnRowsOnly(){
        for(long id:fixtures)jdbc.update("DELETE FROM admin_audit WHERE actor_id=? OR target_account_id=?",id,id);
        for(long id:fixtures){jdbc.update("DELETE FROM account_tokens WHERE account_id=?",id);jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",id);jdbc.update("DELETE FROM accounts WHERE id=?",id);}fixtures.clear();
    }
    private Account fixture(String role,boolean verified,boolean locked,boolean force){
        String address="w07-"+UUID.randomUUID()+"@example.invalid";
        memberService.register(address,"<script>needle%_ 🍚</script>",PASSWORD,PASSWORD);
        var account=accounts.findByEmailLogin(address).orElseThrow();fixtures.add(account.getId());
        // Synthetic identity state only in the test DB; real verification was proved separately in W06.
        jdbc.update("UPDATE accounts SET role=?,email_verified_at=CASE WHEN ? THEN UTC_TIMESTAMP(6) ELSE NULL END,locked=?,must_change_password=? WHERE id=?",role,verified,locked,force,account.getId());
        jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",account.getId());return accounts.findById(account.getId()).orElseThrow();
    }
    private AccountPrincipal principal(Account account){return new AccountPrincipal(accounts.findById(account.getId()).orElseThrow());}
    private Account track(AdminAccountService.UserView user){var a=accounts.findByEmailLogin(user.email().toLowerCase(Locale.ROOT)).orElseThrow();fixtures.add(a.getId());return a;}
    private long auditCount(){return jdbc.queryForObject("SELECT COUNT(*) FROM admin_audit",Long.class);}
    private MockHttpSession login(Account account,String password,String redirect) throws Exception{
        return (MockHttpSession)mvc.perform(post("/auth/login").servletPath("/auth/login").with(csrf()).param("email",account.getEmailLogin()).param("password",password))
                .andExpect(redirectedUrl(redirect)).andReturn().getRequest().getSession(false);
    }
    private String address(){return "w07-created-"+UUID.randomUUID()+"@example.invalid";}
    private void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation,String code){assertThatThrownBy(operation).isInstanceOf(AdminAccountException.class).satisfies(e->assertThat(((AdminAccountException)e).code()).isEqualTo(code));}

    @Test void permissionsCsrfForceChangeAndMalformedTypesCannotMutate() throws Exception{
        mvc.perform(get("/api/admin/users")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/users").with(user(principal(member)))).andExpect(status().isForbidden());
        var forced=fixture("ADMIN",true,false,true);
        mvc.perform(get("/admin/users").servletPath("/admin/users").with(user(principal(forced)))).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/users").with(user(principal(first))).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/admin/users").with(user(principal(first))).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"role\":true}")).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/admin/users/"+member.getPublicId()+"/lock").with(user(principal(first))).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"expected_security_revision\":\"0\"}"))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("INVALID_ACCOUNT_INPUT"));
        mvc.perform(post("/api/admin/users/"+member.getPublicId()+"/lock").with(user(principal(first))).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{broken"))
                .andExpect(status().isUnprocessableEntity());assertThat(auditCount()).isZero();
    }
    @Test void listPaginatesFiltersAndEscapesHtmlWithoutSecretFields() throws Exception{
        var actor=principal(first);var result=admin.list(actor,new AdminAccountService.Filter("needle%_","ADMIN",false,true,0,1));
        assertThat(result.total()).isEqualTo(2);assertThat(result.items()).hasSize(1);
        mvc.perform(get("/admin/users").with(user(actor))).andExpect(status().isOk()).andExpect(content().string(containsString("&lt;script&gt;needle%_")))
                .andExpect(content().string(not(containsString("<script>needle")))).andExpect(content().string(containsString("_csrf")));
        mvc.perform(get("/api/admin/users").with(user(actor)).param("size","1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1)).andExpect(jsonPath("$.data.items[0].security_revision").value(0))
                .andExpect(jsonPath("$.data.items[0].password_hash").doesNotExist()).andExpect(jsonPath("$.data.items[0].token_hash").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].email_login").doesNotExist());
        mvc.perform(get("/api/admin/users").with(user(actor)).param("size","101")).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/admin/users").with(user(actor)).param("locked","1")).andExpect(status().isUnprocessableEntity());
    }
    @Test void createRolesRequireRealVerifyAndForcedPasswordFlowAndAuditContainsOnlyChosenMetadata() throws Exception{
        var created=track(admin.create(principal(first),address(),"Createdadmin",PASSWORD,"ADMIN"));
        assertThat(created.isMustChangePassword()).isTrue();assertThat(created.getEmailVerifiedAt()).isNull();assertThat(passwords.matches(PASSWORD,created.getPasswordHash())).isTrue();
        assertThat(auditCount()).isEqualTo(1);
        var columns=jdbc.queryForList("SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='admin_audit'",String.class);
        assertThat(columns).doesNotContain("email","display_name","password","password_hash","token","token_hash","ip","body","message");
        mvc.perform(post("/auth/login").with(csrf()).param("email",created.getEmailLogin()).param("password",PASSWORD)).andExpect(redirectedUrl("/auth/login?error"));
        try(var mail=email.claimNext().orElseThrow()){email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED);email.verify(mail.tokenForTransport().rawForTransport());}
        var limited=login(created,PASSWORD,"/account/password");
        mvc.perform(get("/api/admin/users").servletPath("/api/admin/users").session(limited)).andExpect(status().isForbidden());
        mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").session(limited).with(csrf()).param("current_password",PASSWORD).param("new_password","Changed-synthetic-🍚").param("confirmation","Changed-synthetic-🍚"))
                .andExpect(redirectedUrl("/auth/login?changed"));assertThat(limited.isInvalid()).isTrue();
        var usable=login(created,"Changed-synthetic-🍚","/");mvc.perform(get("/admin/users").session(usable)).andExpect(status().isOk());
        var newMember=track(admin.create(principal(first),address(),"Createdmember",PASSWORD,"MEMBER"));assertThat(newMember.getRole()).isEqualTo(Account.Role.MEMBER);assertThat(newMember.isMustChangePassword()).isTrue();
    }
    @Test void lockRevokesSessionAndTokensAndUnlockKeepsIdentityState() throws Exception{
        var session=login(member,PASSWORD,"/");email.request(member.getEmailLogin(),TokenPurpose.RESET_PASSWORD);
        try(var mail=email.claimNext().orElseThrow()){
            email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED);
            admin.change(principal(first),member.getPublicId(),0,"LOCK",null);
            assertThat(email.isValid(mail.tokenForTransport().rawForTransport(),TokenPurpose.RESET_PASSWORD)).isFalse();
        }
        mvc.perform(get("/account/password").servletPath("/account/password").session(session)).andExpect(status().isUnauthorized());assertThat(session.isInvalid()).isTrue();
        var unlocked=admin.change(principal(first),member.getPublicId(),1,"UNLOCK",null);assertThat(unlocked.locked()).isFalse();assertThat(unlocked.verified()).isTrue();assertThat(unlocked.security_revision()).isEqualTo(2);
        jdbc.update("UPDATE accounts SET locked=TRUE WHERE id=?",unverified.getId());
        var stillUnverified=admin.change(principal(first),unverified.getPublicId(),0,"UNLOCK",null);assertThat(stillUnverified.verified()).isFalse();assertThat(stillUnverified.must_change_password()).isTrue();
    }
    @Test void roleChangeRevokesOldSessionAndNewLoginHasOnlyNewRole() throws Exception{
        var session=login(member,PASSWORD,"/");admin.change(principal(first),member.getPublicId(),0,"ROLE","ADMIN");
        mvc.perform(get("/api/admin/users").session(session)).andExpect(status().isUnauthorized());
        var fresh=login(member,PASSWORD,"/");mvc.perform(get("/api/admin/users").session(fresh)).andExpect(status().isOk());
        mvc.perform(get("/history").session(fresh)).andExpect(status().isForbidden()); // No blanket permission for unfinished/private domains.
        admin.change(principal(first),member.getPublicId(),1,"ROLE","MEMBER");mvc.perform(get("/api/admin/users").session(fresh)).andExpect(status().isUnauthorized());
        var ordinary=login(member,PASSWORD,"/");mvc.perform(get("/api/admin/users").session(ordinary)).andExpect(status().isForbidden());
    }
    @Test void unverifiedAdminCannotReplaceLastUsableAdminAndNoopsOrStaleVersionDoNotAudit(){
        jdbc.update("UPDATE accounts SET locked=TRUE WHERE id=?",second.getId());var actor=principal(first);
        assertCode(()->admin.change(actor,first.getPublicId(),0,"LOCK",null),"LAST_USABLE_ADMIN");
        assertCode(()->admin.change(actor,first.getPublicId(),0,"ROLE","MEMBER"),"LAST_USABLE_ADMIN");
        var noop=admin.change(actor,member.getPublicId(),0,"UNLOCK",null);assertThat(noop.security_revision()).isZero();assertThat(auditCount()).isZero();
        admin.change(actor,member.getPublicId(),0,"LOCK",null);long audits=auditCount();
        assertCode(()->admin.change(actor,member.getPublicId(),0,"UNLOCK",null),"ACCOUNT_REVISION_CONFLICT");assertThat(auditCount()).isEqualTo(audits);
        assertCode(()->admin.change(actor,UUID.randomUUID().toString(),0,"LOCK",null),"ACCOUNT_NOT_FOUND");
    }
    @Test void staleActorCannotUseCachedAdminAuthority(){
        var stale=principal(first);jdbc.update("UPDATE accounts SET role='MEMBER',security_revision=security_revision+1 WHERE id=?",first.getId());
        assertCode(()->admin.create(stale,address(),"Forbidden",PASSWORD,"ADMIN"),"SESSION_EXPIRED");assertThat(auditCount()).isZero();
    }
    @Test void concurrentSelfDemotionsLeaveOneUsableAdmin() throws Exception{concurrentReduction("ROLE","MEMBER");}
    @Test void concurrentSelfLocksLeaveOneUsableAdmin() throws Exception{concurrentReduction("LOCK",null);}
    private void concurrentReduction(String action,String role) throws Exception{
        var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);var a=principal(first);var b=principal(second);
        try{
            Callable<String> one=()->{start.await(10,TimeUnit.SECONDS);try{admin.change(a,first.getPublicId(),0,action,role);return "CHANGED";}catch(AdminAccountException e){return e.code();}};
            Callable<String> two=()->{start.await(10,TimeUnit.SECONDS);try{admin.change(b,second.getPublicId(),0,action,role);return "CHANGED";}catch(AdminAccountException e){return e.code();}};
            var x=pool.submit(one);var y=pool.submit(two);start.countDown();assertThat(List.of(x.get(20,TimeUnit.SECONDS),y.get(20,TimeUnit.SECONDS))).containsExactlyInAnyOrder("CHANGED","LAST_USABLE_ADMIN");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE role='ADMIN' AND locked=FALSE AND email_verified_at IS NOT NULL",Long.class)).isEqualTo(1);assertThat(auditCount()).isEqualTo(1);
        }finally{pool.shutdownNow();assertThat(pool.awaitTermination(20,TimeUnit.SECONDS)).isTrue();}
    }
    @Test void duplicateCreateAndInjectedFailureNeverPartiallyCommit(){
        var actor=principal(first);var created=track(admin.create(actor,address(),"Initial",PASSWORD,"MEMBER"));long audits=auditCount();
        assertCode(()->admin.create(actor,created.getEmailLogin(),"Replacement",PASSWORD,"ADMIN"),"EMAIL_ALREADY_EXISTS");
        assertThat(accounts.findById(created.getId()).orElseThrow().getRole()).isEqualTo(Account.Role.MEMBER);assertThat(auditCount()).isEqualTo(audits);
        String rollbackAddress=address();var template=new TransactionTemplate(transactions);long jobs=jdbc.queryForObject("SELECT COUNT(*) FROM mail_tasks",Long.class);
        assertThatThrownBy(()->template.executeWithoutResult(status->{admin.create(actor,rollbackAddress,"Rollback",PASSWORD,"ADMIN");throw new IllegalStateException("SYNTHETIC_FAILURE");})).hasMessage("SYNTHETIC_FAILURE");
        assertThat(accounts.findByEmailLogin(rollbackAddress)).isEmpty();assertThat(auditCount()).isEqualTo(audits);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_tasks",Long.class)).isEqualTo(jobs);
    }
    @Test void apiCreateAndPatchAreTypedAndSafe() throws Exception{
        String address=address();
        String body="{\"email\":\""+address+"\",\"display_name\":\"Synthetic\",\"temporary_password\":\""+PASSWORD+"\",\"role\":\"MEMBER\"}";
        var result=mvc.perform(post("/api/admin/users").with(user(principal(first))).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.verified").value(false)).andExpect(jsonPath("$.data.must_change_password").value(true)).andExpect(jsonPath("$.data.password_hash").doesNotExist()).andReturn();
        var target=accounts.findByEmailLogin(address).orElseThrow();fixtures.add(target.getId());
        String requestId=json.readTree(result.getResponse().getContentAsString()).get("request_id").asString();
        assertThat(jdbc.queryForObject("SELECT request_id FROM admin_audit WHERE target_account_id=? AND action='CREATE'",String.class,target.getId())).isEqualTo(requestId);
        mvc.perform(patch("/api/admin/users/"+target.getPublicId()+"/role").with(user(principal(first))).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"role\":\"ADMIN\",\"expected_security_revision\":0}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.role").value("ADMIN")).andExpect(jsonPath("$.data.verified").value(false)).andExpect(jsonPath("$.data.security_revision").value(1));
    }
}
