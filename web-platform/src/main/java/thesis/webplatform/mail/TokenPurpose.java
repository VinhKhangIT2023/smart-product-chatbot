package thesis.webplatform.mail;

import java.time.Duration;

public enum TokenPurpose {
    VERIFY_EMAIL(Duration.ofHours(24),"/auth/email/verify"),
    RESET_PASSWORD(Duration.ofMinutes(30),"/auth/password/reset");
    private final Duration lifetime;
    private final String path;
    TokenPurpose(Duration lifetime,String path) { this.lifetime=lifetime; this.path=path; }
    public Duration lifetime() { return lifetime; }
    public String path() { return path; }
}
