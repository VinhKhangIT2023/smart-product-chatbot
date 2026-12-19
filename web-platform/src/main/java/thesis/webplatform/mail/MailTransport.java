package thesis.webplatform.mail;

public interface MailTransport {
    enum Result { SMTP_ACKNOWLEDGED, FAILED_OR_UNKNOWN, RECIPIENT_NOT_ALLOWED }
    Result send(ClaimedMail mail);
}
