package thesis.webplatform.payment;

import java.time.Clock;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import thesis.webplatform.checkout.CheckoutPaymentGateway;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class PaymentRuntimeConfigTest {
    private AnnotationConfigApplicationContext context(Map<String,Object> props){var c=new AnnotationConfigApplicationContext();c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("synthetic",props));c.registerBean(Clock.class,Clock::systemUTC);c.registerBean(PaymentTransitions.class,()->mock(PaymentTransitions.class));c.register(PaymentRuntimeConfig.class);return c;}
    @Test void disabledPaymentRequiresNoMerchantAndCreatesNoGateway(){try(var c=context(Map.of("thesis.payment.enabled","false"))){c.refresh();assertThat(c.getBeansOfType(CheckoutPaymentGateway.class)).isEmpty();assertThat(c.getBeansOfType(VnpayQueryClient.class)).isEmpty();}}
    @Test void enabledMissingMerchantFailsWithSafeCode(){try(var c=context(Map.of("thesis.payment.enabled","true"))){assertThatThrownBy(c::refresh).hasRootCauseMessage("VNPAY_CONFIG_INVALID");}}
    @Test void validSyntheticConfigCreatesClientsWithoutProviderCall(){try(var c=context(Map.of("thesis.payment.enabled","true","thesis.payment.tmn-code","TEST0001","thesis.payment.hash-secret","synthetic-not-merchant-secret","thesis.payment.public-base-url","https://synthetic.ngrok-free.app"))){c.refresh();assertThat(c.getBeansOfType(CheckoutPaymentGateway.class)).hasSize(1);assertThat(c.getBeansOfType(VnpayQueryClient.class)).hasSize(1);}}
}
