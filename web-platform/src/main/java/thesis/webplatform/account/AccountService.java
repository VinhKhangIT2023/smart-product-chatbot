package thesis.webplatform.account;

import jakarta.validation.Validator;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {
    private final AccountRepository accounts;
    private final PasswordEncoder passwords;
    private final Validator validator;
    private final Clock clock;
    private final thesis.webplatform.mail.EmailService email;

    public AccountService(AccountRepository accounts, PasswordEncoder passwords, Validator validator, Clock clock,
                          thesis.webplatform.mail.EmailService email) {
        this.accounts=accounts; this.passwords=passwords; this.validator=validator; this.clock=clock; this.email=email;
    }

    @Transactional
    public void register(String email, String name, String password, String confirmation) {
        var input=AccountInputs.registration(validator,email,name,password,confirmation);
        if (accounts.findByEmailLogin(input.login()).isPresent()) {
            throw new AccountInputException(Map.of("email", "Email này đã được đăng ký."));
        }
        // Database UNIQUE is the final guard when two registrations race.
        var account=accounts.saveAndFlush(Account.register(input.login(),input.delivery(),input.displayName(),
                passwords.encode(password), now()));
        this.email.enqueue(account,thesis.webplatform.mail.TokenPurpose.VERIFY_EMAIL);
    }

    @Transactional
    public void changePassword(AccountPrincipal owner, String current, String password, String confirmation) {
        AccountInputs.password(password,confirmation);
        var account=accounts.findForUpdate(owner.id()).orElseThrow(() -> new BadCredentialsException("Phiên đã hết hiệu lực."));
        if (!owner.isCurrent(account)) throw new BadCredentialsException("Phiên đã hết hiệu lực.");
        if (current == null || current.codePointCount(0,current.length()) > 128
                || !passwords.matches(current,account.getPasswordHash())) {
            throw new AccountInputException(Map.of("current_password", "Mật khẩu hiện tại chưa đúng."));
        }
        account.changePassword(passwords.encode(password),now());
        accounts.flush();
        email.revokeForAccount(account.getId());
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC); }
}
