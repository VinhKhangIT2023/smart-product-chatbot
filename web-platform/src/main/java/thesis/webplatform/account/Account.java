package thesis.webplatform.account;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "accounts")
public class Account {
    public enum Role { MEMBER, ADMIN }
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name="public_id", nullable=false, length=36, columnDefinition="char(36)") private String publicId;
    @Column(name="email_login", nullable=false, length=254) private String emailLogin;
    @Column(name="email_delivery", nullable=false, length=254) private String emailDelivery;
    @Column(name="display_name", nullable=false, length=120) private String displayName;
    @Column(name="password_hash", nullable=false, length=512) private String passwordHash;
    @Enumerated(EnumType.STRING)
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.VARCHAR)
    @Column(nullable=false, length=16) private Role role;
    @Column(nullable=false) private boolean locked;
    @Column(name="email_verified_at") private LocalDateTime emailVerifiedAt;
    @Column(name="must_change_password", nullable=false) private boolean mustChangePassword;
    @Column(name="security_revision", nullable=false) private long securityRevision;
    @Version @Column(name="row_version", nullable=false) private long rowVersion;
    @Column(name="created_at", nullable=false) private LocalDateTime createdAt;
    @Column(name="updated_at", nullable=false) private LocalDateTime updatedAt;

    protected Account() {}

    public static Account register(String login, String delivery, String name, String hash, LocalDateTime now) {
        var account = new Account();
        account.publicId = UUID.randomUUID().toString();
        account.emailLogin = login;
        account.emailDelivery = delivery;
        account.displayName = name;
        account.passwordHash = hash;
        account.role = Role.MEMBER;
        account.createdAt = now;
        account.updatedAt = now;
        return account;
    }

    public void changePassword(String hash, LocalDateTime now) {
        passwordHash = hash;
        mustChangePassword = false;
        securityRevision = Math.incrementExact(securityRevision);
        updatedAt = now;
    }

    public void verifyEmail(LocalDateTime now) {
        emailVerifiedAt=now;
        securityRevision=Math.incrementExact(securityRevision);
        updatedAt=now;
    }

    public static Account initialAdmin(String login,String delivery,String name,String hash,LocalDateTime now) {
        var account=register(login,delivery,name,hash,now);
        account.role=Role.ADMIN;
        account.mustChangePassword=true;
        return account;
    }

    public static Account adminCreated(String login,String delivery,String name,String hash,Role role,LocalDateTime now) {
        var account=register(login,delivery,name,hash,now);
        account.role=role;
        account.mustChangePassword=true;
        return account;
    }

    public void changeAccess(Role newRole,boolean newLocked,LocalDateTime now) {
        role=newRole;
        locked=newLocked;
        securityRevision=Math.incrementExact(securityRevision);
        updatedAt=now;
    }

    public Long getId() { return id; }
    public String getPublicId() { return publicId; }
    public String getEmailLogin() { return emailLogin; }
    public String getEmailDelivery() { return emailDelivery; }
    public String getDisplayName() { return displayName; }
    public String getPasswordHash() { return passwordHash; }
    public Role getRole() { return role; }
    public boolean isLocked() { return locked; }
    public LocalDateTime getEmailVerifiedAt() { return emailVerifiedAt; }
    public boolean isMustChangePassword() { return mustChangePassword; }
    public long getSecurityRevision() { return securityRevision; }
}
