package thesis.webplatform.chat.ai;

/** Codes only: upstream body, credentials and raw transport exceptions must not reach logs. */
public final class AiChatException extends RuntimeException {
    public enum Code { CONFIG_INVALID, REQUEST_INVALID, HTTP_CONFLICT, HTTP_REJECTED, TIMEOUT, INTERRUPTED,
        NETWORK_FAILURE, RESPONSE_SIZE_INVALID, CONTENT_TYPE_INVALID, UTF8_INVALID, RESPONSE_INVALID, METADATA_MISMATCH }
    private final Code code;
    public AiChatException(Code code){super("AI_"+code.name());this.code=code;}
    public Code code(){return code;}
    public boolean outcomeUnknown(){return code!=Code.CONFIG_INVALID&&code!=Code.REQUEST_INVALID;}
}
