package thesis.webplatform.mail;

public final class InvalidEmailTokenException extends RuntimeException {
    public InvalidEmailTokenException() { super("Link không hợp lệ hoặc đã hết hiệu lực. Vui lòng yêu cầu link mới."); }
}
