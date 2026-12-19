package thesis.webplatform.account;

import jakarta.validation.Validator;
import java.time.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.mail.*;

@Service
public class AdminBootstrapService {
    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final PasswordEncoder passwords;
    private final Validator validator;
    private final EmailService email;
    private final Clock clock;
    public AdminBootstrapService(JdbcTemplate jdbc,AccountRepository accounts,PasswordEncoder passwords,
                                 Validator validator,EmailService email,Clock clock) {
        this.jdbc=jdbc;this.accounts=accounts;this.passwords=passwords;this.validator=validator;this.email=email;this.clock=clock;
    }
    @Transactional
    public void bootstrap(String address,String name,String password) {
        var input=AccountInputs.registration(validator,address,name,password,password);
        var marker=jdbc.queryForObject("SELECT bootstrap_account_id FROM admin_guard WHERE id=1 FOR UPDATE",Long.class);
        // Current locking reads after the singleton lock: no stale REPEATABLE_READ decisions.
        var existingAdmins=jdbc.queryForList("SELECT id FROM accounts WHERE role='ADMIN' FOR UPDATE");
        var existingEmail=jdbc.queryForList("SELECT id FROM accounts WHERE email_login=? FOR UPDATE",input.login());
        if(marker!=null || !existingAdmins.isEmpty() || !existingEmail.isEmpty()) throw new BootstrapRefusedException();
        LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        var account=accounts.saveAndFlush(Account.initialAdmin(input.login(),input.delivery(),input.displayName(),passwords.encode(password),now));
        email.enqueue(account,TokenPurpose.VERIFY_EMAIL);
        jdbc.update("UPDATE admin_guard SET bootstrap_account_id=?,bootstrap_completed_at=?,revision=revision+1 WHERE id=1",account.getId(),now);
    }
}
