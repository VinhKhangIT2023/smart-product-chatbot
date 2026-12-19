package thesis.webplatform.mail;

/** Transport data lives only in this process; never serialize it or log its fields. */
public final class ClaimedMail implements AutoCloseable {
    private final long taskId,accountId;
    private final String claimId;
    private final TokenPurpose purpose;
    private String recipient;
    private final TokenCodec.Minted token;
    ClaimedMail(long taskId,long accountId,String claimId,TokenPurpose purpose,String recipient,TokenCodec.Minted token) {
        this.taskId=taskId; this.accountId=accountId; this.claimId=claimId; this.purpose=purpose;
        this.recipient=recipient; this.token=token;
    }
    public long taskId() { return taskId; }
    public long accountId() { return accountId; }
    public String claimId() { return claimId; }
    public TokenPurpose purpose() { return purpose; }
    public String recipientForTransport() { return recipient; }
    public TokenCodec.Minted tokenForTransport() { return token; }
    @Override public void close() { recipient=null; token.release(); }
    @Override public String toString() { return "ClaimedMail[redacted]"; }
}
