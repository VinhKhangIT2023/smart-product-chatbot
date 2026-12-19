package thesis.webplatform.account;

import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountDetailsService implements UserDetailsService {
    private final AccountRepository accounts;
    public AccountDetailsService(AccountRepository accounts) { this.accounts=accounts; }
    @Override @Transactional(readOnly=true)
    public UserDetails loadUserByUsername(String email) {
        return accounts.findByEmailLogin(AccountInputs.loginKey(email)).map(AccountPrincipal::new)
                .orElseThrow(() -> new UsernameNotFoundException("Không thể đăng nhập."));
    }
}
