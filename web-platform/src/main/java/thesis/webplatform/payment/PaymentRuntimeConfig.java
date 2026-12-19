package thesis.webplatform.payment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import thesis.webplatform.checkout.CheckoutPaymentGateway;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="thesis.payment.enabled",havingValue="true")
public class PaymentRuntimeConfig {
    @Bean VnpayProtocol vnpayProtocol(@Value("${thesis.payment.tmn-code:}")String terminal,@Value("${thesis.payment.hash-secret:}")String secret){return new VnpayProtocol(terminal,secret);}
    @Bean VnpayPayRequest vnpayPayRequest(VnpayProtocol protocol,@Value("${thesis.payment.tmn-code:}")String terminal,
                                        @Value("${thesis.payment.public-base-url:}")String base,
                                        @Value("${thesis.payment.local-return:false}")boolean localReturn){
        return new VnpayPayRequest(protocol,terminal,base,localReturn);
    }
    @Bean PaymentAvailability paymentAvailability(@Value("${thesis.payment.public-base-url:}")String base,java.time.Clock clock){return new PaymentAvailability(base,clock);}
    @Bean CheckoutPaymentGateway vnpayGateway(PaymentTransitions transitions,VnpayPayRequest requests,PaymentAvailability availability){return new VnpayGateway(transitions,requests,availability);}
    @Bean VnpayQueryClient vnpayQueryClient(VnpayProtocol protocol,@Value("${thesis.payment.tmn-code:}")String terminal,java.time.Clock clock){return new VnpayQueryClient(protocol,terminal,clock);}
}
