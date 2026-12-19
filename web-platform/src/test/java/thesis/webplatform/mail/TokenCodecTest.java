package thesis.webplatform.mail;

import java.time.Duration;
import java.net.URI;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class TokenCodecTest {
    @Test void randomTokensAreCanonicalHashOnlyAndCannotAccidentallyPrintSecrets() {
        var codec=new TokenCodec(); var first=codec.mint(); var second=codec.mint();
        assertThat(first.rawForTransport().length()).isEqualTo(43);
        assertThat(first.rawForTransport().equals(second.rawForTransport())).isFalse();
        assertThat(codec.hashForLookup(first.rawForTransport()).orElseThrow().equals(first.hashForPersistence())).isTrue();
        assertThat(first.toString()).isEqualTo("MintedToken[redacted]");
        first.release(); second.release(); assertThatThrownBy(first::rawForTransport).isInstanceOf(IllegalStateException.class);
        for (String bad:new String[]{"", "x".repeat(10000),"?token=abc","=".repeat(43),"é".repeat(43)}) {
            assertThat(codec.hashForLookup(bad).isEmpty()).isTrue();
        }
        assertThat(codec.hashForLookup(null).isEmpty()).isTrue();
    }
    @Test void configuredLinksUseTrustedOriginAndPreserveConfirmedLifetimes() {
        var token=new TokenCodec().mint(); var links=new MailLinkFactory("http://127.0.0.1:8080/");
        var verify=URI.create(links.link(TokenPurpose.VERIFY_EMAIL,token));
        assertThat(verify.getHost()).isEqualTo("127.0.0.1"); assertThat(verify.getPath()).isEqualTo("/auth/email/verify");
        assertThat(verify.getQuery().equals("token="+token.rawForTransport())).isTrue(); token.release();
        assertThat(TokenPurpose.VERIFY_EMAIL.lifetime()).isEqualTo(Duration.ofHours(24));
        assertThat(TokenPurpose.RESET_PASSWORD.lifetime()).isEqualTo(Duration.ofMinutes(30));
        for (String invalid:new String[]{"http://example.invalid","https://user:password@example.invalid","https://example.invalid/?token=x","https://example.invalid/#part","https://example.invalid/unconfigured-context","file:///tmp"}) {
            assertThatThrownBy(()->new MailLinkFactory(invalid)).hasMessage("Invalid trusted mail base URL.");
        }
    }
}
