package thesis.webplatform;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import thesis.webplatform.account.*;
import thesis.webplatform.mail.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class AdminBootstrapIT {
    @Autowired AdminBootstrapService bootstrap;
    @Autowired AccountService accountService;
    @Autowired AccountRepository accounts;
    @Autowired EmailService email;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MockMvc mvc;
    final List<Long> fixtures=new ArrayList<>();
    String address;
    static final String PASSWORD="Temporary-admin-🍚";
    @BeforeEach void confirmedEmptyTestGuard() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        assertThat(jdbc.queryForObject("SELECT bootstrap_account_id FROM admin_guard WHERE id=1",Long.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE role='ADMIN'",Integer.class)).isZero();
        address="w06-"+UUID.randomUUID()+"@example.invalid";
    }
    @AfterEach void cleanupOnlyOwnSyntheticFixtureAndItsMarker() {
        for (Long id:fixtures) {
            jdbc.update("UPDATE admin_guard SET bootstrap_account_id=NULL,bootstrap_completed_at=NULL,revision=0 WHERE id=1 AND bootstrap_account_id=?",id);
            jdbc.update("DELETE FROM account_tokens WHERE account_id=?",id);
            jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",id);
            jdbc.update("DELETE FROM accounts WHERE id=?",id);
        }
    }
    private Account tracked(String address) { var account=accounts.findByEmailLogin(address).orElseThrow(); fixtures.add(account.getId()); return account; }

    @Test void bootstrapUnverifiedForceChangeRerunRefusedAndVerifyLimitedChangeRelogin() throws Exception {
        bootstrap.bootstrap(address,"Admin tổng hợp",PASSWORD); var account=tracked(address);
        assertThat(account.getRole()).isEqualTo(Account.Role.ADMIN); assertThat(account.isMustChangePassword()).isTrue();
        assertThat(account.getEmailVerifiedAt()).isNull(); assertThat(passwords.matches(PASSWORD,account.getPasswordHash())).isTrue();
        assertThat(jdbc.queryForObject("SELECT bootstrap_account_id FROM admin_guard WHERE id=1",Long.class)).isEqualTo(account.getId());
        assertThatThrownBy(()->bootstrap.bootstrap(address,"Không ghi đè",PASSWORD)).isInstanceOf(BootstrapRefusedException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts WHERE role='ADMIN'",Integer.class)).isEqualTo(1);
        mvc.perform(post("/auth/login").with(csrf()).param("email",address).param("password",PASSWORD)).andExpect(redirectedUrl("/auth/login?error"));
        try (var mail=email.claimNext().orElseThrow()) {
            email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED); // STUB only, never Gmail proof.
            email.verify(mail.tokenForTransport().rawForTransport());
        }
        var session=(MockHttpSession)mvc.perform(post("/auth/login").with(csrf()).param("email",address).param("password",PASSWORD))
                .andExpect(redirectedUrl("/account/password")).andReturn().getRequest().getSession(false);
        mvc.perform(get("/products").session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/account/password").servletPath("/account/password").session(session)).andExpect(status().isOk());
        mvc.perform(post("/auth/password/change").servletPath("/auth/password/change").session(session).with(csrf()).param("current_password",PASSWORD)
                .param("new_password","Permanent-admin-🍚").param("confirmation","Permanent-admin-🍚"))
                .andExpect(redirectedUrl("/auth/login?changed"));
        assertThat(session.isInvalid()).isTrue();
        var fresh=(MockHttpSession)mvc.perform(post("/auth/login").with(csrf()).param("email",address).param("password","Permanent-admin-🍚"))
                .andExpect(redirectedUrl("/")).andReturn().getRequest().getSession(false);
        var principal=(AccountPrincipal)((SecurityContext)fresh.getAttribute("SPRING_SECURITY_CONTEXT")).getAuthentication().getPrincipal();
        assertThat(principal.mustChangePassword()).isFalse(); assertThat(principal.getAuthorities().stream().anyMatch(a->a.getAuthority().equals("ROLE_ADMIN"))).isTrue();
        assertThatThrownBy(()->bootstrap.bootstrap("another@example.invalid","Other",PASSWORD)).isInstanceOf(BootstrapRefusedException.class);
    }

    @Test void twoConcurrentBootstrapTransactionsOnlyOneAdminMarkerAndJob() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start=new CountDownLatch(1);
            Callable<Boolean> operation=()->{ start.await(10,TimeUnit.SECONDS); try {bootstrap.bootstrap(address,"Concurrentadmin",PASSWORD);return true;}catch(BootstrapRefusedException e){return false;} };
            var first=executor.submit(operation);var second=executor.submit(operation);start.countDown();
            int successes=(first.get(15,TimeUnit.SECONDS)?1:0)+(second.get(15,TimeUnit.SECONDS)?1:0);
            var account=tracked(address);
            assertThat(successes).isEqualTo(1); assertThat(jdbc.queryForObject("SELECT bootstrap_account_id FROM admin_guard WHERE id=1",Long.class)).isEqualTo(account.getId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_tasks WHERE account_id=?",Integer.class,account.getId())).isEqualTo(1);
        }finally{executor.shutdownNow();}
    }

    @Test void rollbackAfterMarkerWriteLeavesNoAccountMarkerOrMailRequest() {
        long revisionBefore=jdbc.queryForObject("SELECT revision FROM admin_guard WHERE id=1",Long.class);
        var template=new TransactionTemplate(transactions);
        assertThatThrownBy(()->template.executeWithoutResult(status->{bootstrap.bootstrap(address,"Rollbackadmin",PASSWORD);throw new IllegalStateException("SYNTHETIC_FAILURE_AFTER_WRITES");}))
                .isInstanceOf(IllegalStateException.class);
        assertThat(accounts.findByEmailLogin(address)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT bootstrap_account_id FROM admin_guard WHERE id=1",Long.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_tasks",Integer.class)).isZero();
        // W07 also uses this guard; rollback preserves its preexisting revision, not necessarily zero.
        assertThat(jdbc.queryForObject("SELECT revision FROM admin_guard WHERE id=1",Long.class)).isEqualTo(revisionBefore);
    }

    @Test void existingAdminOrRegisteredEmailRefusesWithoutOverwritingAndNoPublicSeed() throws Exception {
        accountService.register(address,"Existing",PASSWORD,PASSWORD);var account=tracked(address);
        assertThatThrownBy(()->bootstrap.bootstrap(address,"No overwrite",PASSWORD)).isInstanceOf(BootstrapRefusedException.class);
        jdbc.update("UPDATE accounts SET role='ADMIN' WHERE id=?",account.getId());
        assertThatThrownBy(()->bootstrap.bootstrap("different@example.invalid","Other",PASSWORD)).isInstanceOf(BootstrapRefusedException.class);
        assertThat(jdbc.queryForObject("SELECT bootstrap_account_id FROM admin_guard WHERE id=1",Long.class)).isNull();
        assertThat(accounts.findById(account.getId()).orElseThrow().getDisplayName()).isEqualTo("Existing");
        mvc.perform(post("/auth/admin/bootstrap").with(csrf())).andExpect(status().isUnauthorized());
        assertThatThrownBy(()->bootstrap.bootstrap("invalid","", "short")).isInstanceOf(AccountInputException.class);
    }
}
