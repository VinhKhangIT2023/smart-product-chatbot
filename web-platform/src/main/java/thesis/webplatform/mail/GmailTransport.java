package thesis.webplatform.mail;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@ConditionalOnProperty(name="thesis.mail.worker-enabled",havingValue="true")
public final class GmailTransport implements MailTransport {
    private final JavaMailSender sender;
    private final String from;
    private final Set<String> allowed;
    private final MailLinkFactory links;
    public GmailTransport(JavaMailSender sender,@Value("${spring.mail.username}") String from,
                          @Value("${spring.mail.password}") String password,
                          @Value("${thesis.mail.allowed-recipients}") String allowedRecipients,
                          @Value("${thesis.mail.public-base-url}") String base) {
        if (from.isBlank() || !from.toLowerCase(Locale.ROOT).matches("[^\\s@]+@(gmail\\.com|googlemail\\.com)")
                || !password.matches("[A-Za-z0-9]{16}")) throw new IllegalStateException("Local Gmail sender credentials are missing or invalid.");
        this.allowed=new HashSet<>();
        for (String address:allowedRecipients.split(",")) {
            if (!address.isBlank()) allowed.add(address.trim().toLowerCase(Locale.ROOT));
        }
        if (allowed.isEmpty()) throw new IllegalStateException("Explicit local test recipients are required before enabling mail worker.");
        this.sender=sender; this.from=from; this.links=new MailLinkFactory(base);
    }
    @Override public Result send(ClaimedMail mail) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("SMTP must run outside the database transaction.");
        if (!allowed.contains(mail.recipientForTransport().toLowerCase(Locale.ROOT))) return Result.RECIPIENT_NOT_ALLOWED;
        var message=new SimpleMailMessage();
        message.setFrom(from); message.setTo(mail.recipientForTransport());
        boolean verify=mail.purpose()==TokenPurpose.VERIFY_EMAIL;
        message.setSubject(verify ? "Thesis Web — xác minh email" : "Thesis Web — đặt lại mật khẩu");
        message.setText((verify ? "Xác nhận email của bạn trong vòng 24 giờ:\n" : "Đặt lại mật khẩu trong vòng 30 phút:\n")
                +links.link(mail.purpose(),mail.tokenForTransport())
                +"\n\nNếu nhận nhiều thư, chỉ dùng link mới nhất. Nếu bạn không yêu cầu, hãy bỏ qua thư này. Đây là website demo khóa luận.");
        try { sender.send(message); return Result.SMTP_ACKNOWLEDGED; }
        catch (MailException e) {
            // Provider errors can contain recipients/body; never log the exception or pretend delivery succeeded.
            return Result.FAILED_OR_UNKNOWN;
        } finally { message.setText(""); }
    }
}
