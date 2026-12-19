package thesis.webplatform.payment;

import thesis.webplatform.checkout.*;

/** Builds a URL after a current attempt/deadline transaction has committed. */
public final class VnpayGateway implements CheckoutPaymentGateway {
    private final PaymentTransitions transitions;
    private final VnpayPayRequest requests;
    private final PaymentAvailability availability;
    public VnpayGateway(PaymentTransitions transitions,VnpayPayRequest requests,PaymentAvailability availability){this.transitions=transitions;this.requests=requests;this.availability=availability;}
    public void requireConfigured(){availability.requireReady();}
    public String paymentUrl(CheckoutService.OrderView order,String ip){
        if(!availability.probe())return null;
        var current=transitions.payable(order.order_id());
        return current.map(value->requests.url(value,ip)).orElse(null);
    }
    @Override public String toString(){return "VnpayGateway[redacted]";}
}
