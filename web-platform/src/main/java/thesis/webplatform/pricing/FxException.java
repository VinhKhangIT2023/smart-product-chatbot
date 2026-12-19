package thesis.webplatform.pricing;

public final class FxException extends RuntimeException {
    private final String code;
    public FxException(String code) { super(code); this.code=code; }
    public String code() { return code; }
}
