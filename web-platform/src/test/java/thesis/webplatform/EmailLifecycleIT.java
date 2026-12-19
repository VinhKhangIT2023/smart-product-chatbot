package thesis.webplatform;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import thesis.webplatform.account.*;
import thesis.webplatform.mail.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class EmailLifecycleIT {
    static final String PASSWORD="Synthetic-password-🍚";
    @Autowired EmailService email;
    @Autowired AccountService accountService;
    @Autowired AccountRepository accounts;
    @Autowired PasswordEncoder passwords;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired MutableClock clock;
    @Autowired ApplicationContext context;
    long accountId;
    String address;
    @TestConfiguration static class Configuration {
        @Bean @Primary MutableClock testMailClock() { return new MutableClock(); }
    }
    static final class MutableClock extends Clock {
        volatile Instant instant=Instant.parse("2026-10-08T12:00:00Z");
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return instant; }
        void advance(long seconds) { instant=instant.plusSeconds(seconds); }
    }
    @BeforeEach void fixture() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        clock.instant=Instant.parse("2026-10-08T12:00:00Z");
        address="w05-"+UUID.randomUUID()+"@example.invalid";
        accountService.register(address,"Tài khoản tổng hợp",PASSWORD,PASSWORD);
        accountId=accounts.findByEmailLogin(address).orElseThrow().getId();
    }
    @AfterEach void cleanupOnlyOwnedTestFixture() {
        jdbc.update("DELETE FROM account_tokens WHERE account_id=?",accountId);
        jdbc.update("DELETE FROM mail_tasks WHERE account_id=?",accountId);
        jdbc.update("DELETE FROM accounts WHERE id=?",accountId);
    }
    private ClaimedMail claim() { return email.claimNext().orElseThrow(); }
    private String state() { return jdbc.queryForObject("SELECT state FROM mail_tasks WHERE account_id=? ORDER BY id DESC LIMIT 1",String.class,accountId); }
    private int taskCount() { return jdbc.queryForObject("SELECT COUNT(*) FROM mail_tasks WHERE account_id=?",Integer.class,accountId); }
    private int tokenCount(String condition) { return jdbc.queryForObject("SELECT COUNT(*) FROM account_tokens WHERE account_id=? AND "+condition,Integer.class,accountId); }
    private void verifyFixtureThroughRealLifecycle() {
        try (var mail=claim()) {
            email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED);
            email.verify(mail.tokenForTransport().rawForTransport());
        }
    }

    @Test void signupQueuesWithoutTokenAndRealWorkerRemainsAbsent() {
        assertThat(taskCount()).isEqualTo(1); assertThat(state()).isEqualTo("QUEUED");
        assertThat(tokenCount("1=1")).isZero();
        assertThat(accounts.findById(accountId).orElseThrow().getEmailVerifiedAt()).isNull();
        assertThat(context.getBeansOfType(MailWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(MailTransport.class)).isEmpty();
        var columns=jdbc.queryForList("SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('account_tokens','mail_tasks')",String.class);
        assertThat(columns).doesNotContain("token","raw_token","body","link","password","email","ip","user_agent");
    }

    @Test void getDoesNotConsumePostNeedsCsrfAndPurposeAndSingleUse() throws Exception {
        try (var mail=claim()) {
            String raw=mail.tokenForTransport().rawForTransport();
            mvc.perform(get("/auth/email/verify").param("token",raw)).andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control","no-store")).andExpect(header().string("Referrer-Policy","no-referrer"));
            assertThat(tokenCount("consumed_at IS NOT NULL")).isZero();
            assertThat(email.isValid(raw,TokenPurpose.VERIFY_EMAIL)).isTrue();
            mvc.perform(post("/auth/email/verify").param("token",raw)).andExpect(status().isForbidden());
            assertThatThrownBy(()->email.reset(raw,PASSWORD,PASSWORD)).isInstanceOf(InvalidEmailTokenException.class);
            mvc.perform(post("/auth/email/verify").with(csrf()).param("token",raw)).andExpect(status().isOk());
            assertThat(accounts.findById(accountId).orElseThrow().getEmailVerifiedAt()).isNotNull();
            assertThat(tokenCount("consumed_at IS NOT NULL")).isEqualTo(1);
            assertThat(tokenCount("consumed_at IS NOT NULL AND revoked_at IS NOT NULL")).isZero();
            mvc.perform(post("/auth/email/verify").with(csrf()).param("token",raw)).andExpect(status().isUnprocessableEntity());
            assertThat(state()).isEqualTo("FAILED"); // Consume fences an in-flight task, never grants login.
        }
    }

    @Test void preciseExpiryBoundaryForBothPurposesAndRetainedRecords() {
        try (var mail=claim()) {
            String raw=mail.tokenForTransport().rawForTransport();
            clock.advance(86400-1); assertThat(email.isValid(raw,TokenPurpose.VERIFY_EMAIL)).isTrue();
            clock.advance(1); assertThat(email.isValid(raw,TokenPurpose.VERIFY_EMAIL)).isFalse();
            assertThatThrownBy(()->email.verify(raw)).isInstanceOf(InvalidEmailTokenException.class);
            assertThat(tokenCount("1=1")).isEqualTo(1);
        }
        // Recover the expired lease with a fresh link, then verify and request reset.
        try (var mail=claim()) { email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED); email.verify(mail.tokenForTransport().rawForTransport()); }
        email.request(address,TokenPurpose.RESET_PASSWORD);
        try (var mail=claim()) {
            String raw=mail.tokenForTransport().rawForTransport();
            clock.advance(1799); assertThat(email.isValid(raw,TokenPurpose.RESET_PASSWORD)).isTrue();
            clock.advance(1); assertThat(email.isValid(raw,TokenPurpose.RESET_PASSWORD)).isFalse();
            assertThatThrownBy(()->email.reset(raw,PASSWORD,PASSWORD)).isInstanceOf(InvalidEmailTokenException.class);
        }
        assertThat(tokenCount("1=1")).isEqualTo(3); // No demo cleanup.
    }

    @Test void resetRetainsLockAndVerificationInvalidatesSessionAndRevokesOtherTokens() throws Exception {
        verifyFixtureThroughRealLifecycle();
        jdbc.update("UPDATE accounts SET locked=TRUE,must_change_password=TRUE WHERE id=?",accountId);
        email.request(address,TokenPurpose.RESET_PASSWORD);
        try (var mail=claim()) {
            String raw=mail.tokenForTransport().rawForTransport();
            email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED);
            mvc.perform(get("/auth/password/reset").param("token",raw)).andExpect(status().isOk());
            mvc.perform(post("/auth/password/reset").param("token",raw).param("new_password",PASSWORD).param("confirmation",PASSWORD)).andExpect(status().isForbidden());
            mvc.perform(post("/auth/password/reset").with(csrf()).param("token",raw).param("new_password","short").param("confirmation","short")).andExpect(status().isUnprocessableEntity());
            assertThat(email.isValid(raw,TokenPurpose.RESET_PASSWORD)).isTrue();
            String changed="Changed-password-🍚";
            email.reset(raw,changed,changed);
            var account=accounts.findById(accountId).orElseThrow();
            assertThat(account.isLocked()).isTrue(); assertThat(account.getEmailVerifiedAt()).isNotNull();
            assertThat(account.isMustChangePassword()).isFalse(); assertThat(account.getSecurityRevision()).isEqualTo(2);
            assertThat(passwords.matches(changed,account.getPasswordHash())).isTrue();
            assertThat(passwords.matches(PASSWORD,account.getPasswordHash())).isFalse();
            assertThat(email.isValid(raw,TokenPurpose.RESET_PASSWORD)).isFalse();
            assertThat(tokenCount("consumed_at IS NULL AND revoked_at IS NULL")).isZero();
        }
    }

    @Test void twoRealTransactionsOnlyOneConsumeAndOnlyOnePendingRequest() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        try (var mail=claim()) {
            String raw=mail.tokenForTransport().rawForTransport();
            CountDownLatch start=new CountDownLatch(1);
            Callable<Boolean> operation=()->{ start.await(10,TimeUnit.SECONDS); try { email.verify(raw); return true; } catch (InvalidEmailTokenException e) { return false; } };
            var first=executor.submit(operation); var second=executor.submit(operation); start.countDown();
            int successes=(first.get(15,TimeUnit.SECONDS) ? 1:0)+(second.get(15,TimeUnit.SECONDS) ? 1:0);
            assertThat(successes).isEqualTo(1); assertThat(tokenCount("consumed_at IS NOT NULL")).isEqualTo(1);
            CountDownLatch requestsStart=new CountDownLatch(1);
            Callable<Void> request=()->{ requestsStart.await(10,TimeUnit.SECONDS); email.request(address,TokenPurpose.RESET_PASSWORD); return null; };
            var r1=executor.submit(request); var r2=executor.submit(request); requestsStart.countDown(); r1.get(15,TimeUnit.SECONDS); r2.get(15,TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_tasks WHERE account_id=? AND state='QUEUED'",Integer.class,accountId)).isEqualTo(1);
        } finally { executor.shutdownNow(); }
    }

    @Test void leaseCrashRecoveryMintsNewLinkAndFencesLateAck() {
        try (var first=claim()) {
            String old=first.tokenForTransport().rawForTransport();
            assertThat(email.claimNext()).isEmpty(); clock.advance(60);
            email.finish(first,MailTransport.Result.SMTP_ACKNOWLEDGED); assertThat(state()).isEqualTo("SENDING");
            try (var successor=claim()) {
                String fresh=successor.tokenForTransport().rawForTransport();
                assertThat(old.equals(fresh)).isFalse(); assertThat(email.isValid(old,TokenPurpose.VERIFY_EMAIL)).isFalse();
                email.finish(first,MailTransport.Result.FAILED_OR_UNKNOWN);
                assertThat(email.isValid(fresh,TokenPurpose.VERIFY_EMAIL)).isTrue(); assertThat(state()).isEqualTo("SENDING");
                // STUB ACK is not real SMTP/mailbox proof.
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                email.finish(successor,MailTransport.Result.SMTP_ACKNOWLEDGED); assertThat(state()).isEqualTo("SENT");
                assertThat(tokenCount("1=1")).isEqualTo(2); assertThat(tokenCount("revoked_at IS NOT NULL")).isEqualTo(1);
            }
        }
    }

    @Test void boundedRetriesRevokeUnknownLinksAndCooldownHourlyLimitDeduplicate() {
        try (var mail=claim()) {
            email.finish(mail,MailTransport.Result.FAILED_OR_UNKNOWN);
            assertThat(state()).isEqualTo("RETRY"); assertThat(email.isValid(mail.tokenForTransport().rawForTransport(),TokenPurpose.VERIFY_EMAIL)).isFalse();
        }
        assertThat(email.claimNext()).isEmpty(); clock.advance(30);
        try (var mail=claim()) { email.finish(mail,MailTransport.Result.FAILED_OR_UNKNOWN); }
        clock.advance(119); assertThat(email.claimNext()).isEmpty(); clock.advance(1);
        try (var mail=claim()) { email.finish(mail,MailTransport.Result.FAILED_OR_UNKNOWN); }
        assertThat(state()).isEqualTo("FAILED"); assertThat(tokenCount("revoked_at IS NOT NULL")).isEqualTo(3);
        for (int i=0;i<4;i++) {
            clock.advance(61); email.request(address,TokenPurpose.VERIFY_EMAIL);
            try (var mail=claim()) { email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED); }
            email.request(address,TokenPurpose.VERIFY_EMAIL); assertThat(taskCount()).isEqualTo(i+2);
        }
        clock.advance(61); email.request(address,TokenPurpose.VERIFY_EMAIL); assertThat(taskCount()).isEqualTo(5);
        clock.advance(3600); email.request(address,TokenPurpose.VERIFY_EMAIL); assertThat(taskCount()).isEqualTo(6);
    }

    @Test void forgotResendGenericAndCsrfNoVerificationOfUnknownOrIneligibleAccount() throws Exception {
        for (String path:List.of("/auth/password/forgot","/auth/email/resend-verification")) {
            mvc.perform(post(path).param("email",address)).andExpect(status().isForbidden());
            var known=mvc.perform(post(path).with(csrf()).param("email",address)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            var unknown=mvc.perform(post(path).with(csrf()).param("email","unknown@example.invalid")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            // CSRF hidden values vary; compare the common outcome attribute, not tokens or body dumps.
            assertThat(known.contains("Đã tiếp nhận yêu cầu")).isTrue(); assertThat(unknown.contains("Đã tiếp nhận yêu cầu")).isTrue();
            mvc.perform(post(path).with(csrf()).param("email","invalid")).andExpect(status().isUnprocessableEntity());
        }
        assertThat(taskCount()).isEqualTo(1); assertThat(accounts.findById(accountId).orElseThrow().getEmailVerifiedAt()).isNull();
    }

    @Test void passwordChangeRevokesResetAndFencesInFlightMail() {
        verifyFixtureThroughRealLifecycle(); email.request(address,TokenPurpose.RESET_PASSWORD);
        try (var mail=claim()) {
            String raw=mail.tokenForTransport().rawForTransport();
            var account=accounts.findById(accountId).orElseThrow();
            var owner=new AccountPrincipal(account);
            accountService.changePassword(owner,PASSWORD,"Changed-password-🍚","Changed-password-🍚");
            assertThat(email.isValid(raw,TokenPurpose.RESET_PASSWORD)).isFalse(); assertThat(state()).isEqualTo("FAILED");
            email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED); assertThat(state()).isEqualTo("FAILED");
        }
    }

    @Test void twoWorkersCanOnlyClaimOneLeaseAndCrashAttemptsAreBounded() throws Exception {
        var executor=Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start=new CountDownLatch(1);
            Callable<Optional<ClaimedMail>> operation=()->{ start.await(10,TimeUnit.SECONDS); return email.claimNext(); };
            var first=executor.submit(operation); var second=executor.submit(operation); start.countDown();
            var claims=List.of(first.get(15,TimeUnit.SECONDS),second.get(15,TimeUnit.SECONDS));
            assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            for (var result:claims) result.ifPresent(ClaimedMail::close);
            clock.advance(60); try (var mail=claim()) { assertThat(mail.toString()).isEqualTo("ClaimedMail[redacted]"); }
            clock.advance(60); try (var mail=claim()) { assertThat(mail.toString()).isEqualTo("ClaimedMail[redacted]"); }
            clock.advance(60); assertThat(email.claimNext()).isEmpty(); assertThat(state()).isEqualTo("FAILED");
            assertThat(tokenCount("consumed_at IS NULL AND revoked_at IS NULL")).isZero();
        } finally { executor.shutdownNow(); }
    }

    @Test void unverifiedCannotResetEvenWithSyntheticResetHashAndDisallowedRecipientIsTerminal() {
        var codec=new TokenCodec();
        try (var mail=claim()) { email.finish(mail,MailTransport.Result.RECIPIENT_NOT_ALLOWED); }
        assertThat(state()).isEqualTo("FAILED"); assertThat(tokenCount("revoked_at IS NOT NULL")).isEqualTo(1);
        var minted=codec.mint();
        try {
            LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
            jdbc.update("INSERT INTO account_tokens(account_id,purpose,token_hash,issued_security_revision,issued_claim_id,issued_at,expires_at) VALUES(?,'RESET_PASSWORD',?,0,?,?,?)",
                    accountId,minted.hashForPersistence(),UUID.randomUUID().toString(),now,now.plusMinutes(30));
            assertThat(email.isValid(minted.rawForTransport(),TokenPurpose.RESET_PASSWORD)).isFalse();
            assertThatThrownBy(()->email.reset(minted.rawForTransport(),PASSWORD,PASSWORD)).isInstanceOf(InvalidEmailTokenException.class);
            assertThat(accounts.findById(accountId).orElseThrow().getEmailVerifiedAt()).isNull();
        } finally { minted.release(); }
    }

    @Test void resetViaAnonymousPostRevokesExistingLoginAndDoesNotAutomaticallyLogin() throws Exception {
        verifyFixtureThroughRealLifecycle();
        var session=(org.springframework.mock.web.MockHttpSession)mvc.perform(post("/auth/login").with(csrf()).param("email",address).param("password",PASSWORD))
                .andExpect(status().isFound()).andReturn().getRequest().getSession(false);
        email.request(address,TokenPurpose.RESET_PASSWORD);
        try (var mail=claim()) {
            email.finish(mail,MailTransport.Result.SMTP_ACKNOWLEDGED);
            var result=mvc.perform(post("/auth/password/reset").with(csrf()).param("token",mail.tokenForTransport().rawForTransport())
                    .param("new_password","New-password-🍚").param("confirmation","New-password-🍚"))
                    .andExpect(status().isOk()).andReturn();
            assertThat(result.getRequest().getSession(false)).isNull();
            mvc.perform(get("/account/password").session(session)).andExpect(status().isUnauthorized());
            assertThat(session.isInvalid()).isTrue();
        }
    }
}
