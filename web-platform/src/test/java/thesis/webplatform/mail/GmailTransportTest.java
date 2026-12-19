package thesis.webplatform.mail;

import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mail.*;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GmailTransportTest {
    @Test void onlyExplicitRecipientAndTrustedOriginNoDatabaseTransactionAndRedactedFailures() {
        var sender=mock(JavaMailSender.class);
        var transport=new GmailTransport(sender,"test@example.invalid","dummy-test-password","owned@example.invalid","http://127.0.0.1:8080");
        doAnswer(invocation->{
            SimpleMailMessage message=invocation.getArgument(0);
            assertThat(message.getText()!=null && message.getText().contains("http://127.0.0.1:8080/auth/email/verify?token=")).isTrue();
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return null;
        }).when(sender).send(any(SimpleMailMessage.class));
        var codec=new TokenCodec();
        try (var mail=new ClaimedMail(1,1,UUID.randomUUID().toString(),TokenPurpose.VERIFY_EMAIL,"owned@example.invalid",codec.mint())) {
            assertThat(transport.send(mail)).isEqualTo(MailTransport.Result.SMTP_ACKNOWLEDGED);
            assertThat(mail.toString()).isEqualTo("ClaimedMail[redacted]");
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try { assertThatThrownBy(()->transport.send(mail)).isInstanceOf(IllegalStateException.class); }
            finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
            doThrow(new MailSendException("Synthetic provider failure; never emit its body.")).when(sender).send(any(SimpleMailMessage.class));
            assertThat(transport.send(mail)).isEqualTo(MailTransport.Result.FAILED_OR_UNKNOWN);
        }
        reset(sender);
        try (var mail=new ClaimedMail(1,1,UUID.randomUUID().toString(),TokenPurpose.RESET_PASSWORD,"not-authorized@example.invalid",codec.mint())) {
            assertThat(transport.send(mail)).isEqualTo(MailTransport.Result.RECIPIENT_NOT_ALLOWED);
            verifyNoInteractions(sender);
        }
        assertThatThrownBy(()->new GmailTransport(sender,"","","","http://127.0.0.1:8080")).isInstanceOf(IllegalStateException.class);
    }

    @Test void guestThrottleCountsAllRequestsResetsAfterOneHourAndSeparatesPeers() {
        Clock start=Clock.fixed(Instant.parse("2026-10-08T12:00:00Z"),ZoneOffset.UTC);
        class Mutable extends Clock {
            Instant value=start.instant();
            public Instant instant() { return value; }
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
        }
        var clock=new Mutable(); var throttle=new GuestMailThrottle(clock);
        for (int i=0;i<20;i++) assertThat(throttle.allow("127.0.0.1")).isTrue();
        assertThat(throttle.allow("127.0.0.1")).isFalse();
        assertThat(throttle.allow("127.0.0.2")).isTrue();
        clock.value=clock.value.plusSeconds(3599); assertThat(throttle.allow("127.0.0.1")).isFalse();
        clock.value=clock.value.plusSeconds(1); assertThat(throttle.allow("127.0.0.1")).isTrue();
    }
}

