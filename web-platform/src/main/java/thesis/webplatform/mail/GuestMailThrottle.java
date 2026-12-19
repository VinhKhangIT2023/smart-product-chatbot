package thesis.webplatform.mail;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Bounded local-demo limiter. Keys are keyed hashes and never persisted or logged. */
@Component
public final class GuestMailThrottle {
    private final Clock clock;
    private final byte[] key=new byte[32];
    private final Map<String,Bucket> buckets=new HashMap<>();
    public GuestMailThrottle(Clock clock) { this.clock=clock; new SecureRandom().nextBytes(key); }
    public synchronized boolean allow(String peer) {
        Instant now=clock.instant();
        buckets.entrySet().removeIf(e->!e.getValue().start.plusSeconds(3600).isAfter(now));
        String hash=key(peer==null ? "unknown" : peer);
        var bucket=buckets.get(hash);
        if (bucket==null) {
            if (buckets.size()>=10_000) return false;
            bucket=new Bucket(now); buckets.put(hash,bucket);
        }
        if (bucket.requests>=20) return false;
        bucket.requests++; return true;
    }
    private String key(String value) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key,"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException("Mail throttle key unavailable."); }
    }
    private static final class Bucket {
        final Instant start; int requests;
        Bucket(Instant start) { this.start=start; }
    }
}
