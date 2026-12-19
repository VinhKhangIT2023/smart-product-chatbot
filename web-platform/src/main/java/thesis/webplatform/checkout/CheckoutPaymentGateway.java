package thesis.webplatform.checkout;

/** W16 supplies the configured sandbox adapter; no default or fake gateway bean. */
public interface CheckoutPaymentGateway {
    void requireConfigured();
    String paymentUrl(CheckoutService.OrderView order,String clientIp);
}
