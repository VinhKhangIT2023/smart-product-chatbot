package thesis.webplatform.config;

import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PasswordConfigTest {
    @Test void hashesHaveRandomSaltVersionAndSurviveEncoderReconstruction() {
        var encoder=new PasswordConfig().passwordEncoder();
        var restored=new PasswordConfig().passwordEncoder();
        String value=" 123456 ";
        String first=encoder.encode(value), second=encoder.encode(value);
        assertThat(first.equals(second)).isFalse();
        assertThat(first.startsWith("{pbkdf2@SpringSecurity_v5_8}")).isTrue();
        assertThat(restored.matches(value,first)).isTrue();
        assertThat(restored.matches("123456",first)).isFalse();
        assertThat(restored.matches("wrong-password",first)).isFalse();
    }

    @Test void benchmarkPinnedCostAtShortLongAndUnicodeBoundaries() {
        var encoder=new PasswordConfig().passwordEncoder();
        encoder.matches("warmup-fixture",encoder.encode("warmup-fixture"));
        for (String value : new String[]{"a".repeat(8), "a".repeat(128), "🍚".repeat(128)}) {
            var encodeMs=new ArrayList<Double>(); var matchMs=new ArrayList<Double>(); var wrongMs=new ArrayList<Double>();
            for (int i=0;i<5;i++) {
                long started=System.nanoTime(); String hash=encoder.encode(value);
                encodeMs.add((System.nanoTime()-started)/1_000_000d);
                started=System.nanoTime(); boolean matched=encoder.matches(value,hash);
                matchMs.add((System.nanoTime()-started)/1_000_000d);
                started=System.nanoTime(); boolean wrong=encoder.matches("wrong-password",hash);
                wrongMs.add((System.nanoTime()-started)/1_000_000d);
                assertThat(matched).isTrue(); assertThat(wrong).isFalse();
            }
            // Measurements only; never emit raw passwords/hashes or pretend this is AI latency.
            System.out.printf("PBKDF2_BENCH codepoints=%d utf16=%d samples=5 encode_ms=%s match_ms=%s wrong_ms=%s%n",
                    value.codePointCount(0,value.length()),value.length(),encodeMs,matchMs,wrongMs);
        }
    }
}
