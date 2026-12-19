package thesis.webplatform.payment;

/** Only fixed safe codes; no provider body, URL, signature or transport exception detail. */
public final class VnpayQueryException extends RuntimeException {
    public VnpayQueryException(String code){super(code);}
}
