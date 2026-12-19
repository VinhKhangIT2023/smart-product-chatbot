package thesis.webplatform.account;

import java.util.Collection;
import java.util.List;
import org.springframework.security.core.CredentialsContainer;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

public final class AccountPrincipal implements UserDetails, CredentialsContainer {
    private final Long id;
    private final String email;
    private final Account.Role role;
    private final long revision;
    private final boolean locked, verified, mustChange;
    private String passwordHash;

    public AccountPrincipal(Account account) {
        id=account.getId(); email=account.getEmailLogin(); role=account.getRole();
        revision=account.getSecurityRevision(); locked=account.isLocked();
        verified=account.getEmailVerifiedAt()!=null; mustChange=account.isMustChangePassword();
        passwordHash=account.getPasswordHash();
    }
    public Long id() { return id; }
    public Account.Role role() { return role; }
    public long securityRevision() { return revision; }
    public boolean mustChangePassword() { return mustChange; }
    public boolean isCurrent(Account account) {
        return id.equals(account.getId()) && revision==account.getSecurityRevision()
                && role==account.getRole() && !account.isLocked() && account.getEmailVerifiedAt()!=null
                && mustChange==account.isMustChangePassword();
    }
    @Override public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority("ROLE_"+role.name()));
    }
    @Override public String getPassword() { return passwordHash; }
    @Override public String getUsername() { return email; }
    @Override public boolean isAccountNonLocked() { return !locked; }
    @Override public boolean isEnabled() { return verified; }
    @Override public void eraseCredentials() { passwordHash=null; }
}
