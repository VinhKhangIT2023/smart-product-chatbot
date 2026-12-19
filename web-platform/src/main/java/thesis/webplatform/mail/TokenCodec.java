package thesis.webplatform.mail;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public final class TokenCodec {
    private final SecureRandom random=new SecureRandom();
    public static final class Minted {
        private String raw;
        private final String hash;
        private Minted(String raw,String hash) { this.raw=raw; this.hash=hash; }
        public String rawForTransport() {
            if (raw==null) throw new IllegalStateException("Token transport value already released.");
            return raw;
        }
        public String hashForPersistence() { return hash; }
        public void release() { raw=null; }
        @Override public String toString() { return "MintedToken[redacted]"; }
    }
    public Minted mint() {
        byte[] entropy=new byte[32]; random.nextBytes(entropy);
        String raw=Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        Arrays.fill(entropy,(byte)0);
        return new Minted(raw,hash(raw));
    }
    public Optional<String> hashForLookup(String raw) {
        if (raw==null || !raw.matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        try {
            byte[] decoded=Base64.getUrlDecoder().decode(raw);
            boolean canonical=decoded.length==32 && Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(raw);
            Arrays.fill(decoded,(byte)0);
            return canonical ? Optional.of(hash(raw)) : Optional.empty();
        } catch (IllegalArgumentException e) { return Optional.empty(); }
    }
    private static String hash(String raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable"); }
    }
}
