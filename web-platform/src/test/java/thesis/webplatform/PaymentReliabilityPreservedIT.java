package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import thesis.webplatform.checkout.*;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Retained test DB only; all synthetic accounts/orders/claims are rolled back. */
class PaymentReliabilityPreservedIT extends CheckoutM5PreservedIT {
    PaymentQueryJobs jobs(long seconds){var later=Clock.fixed(at.plusSeconds(seconds),ZoneOffset.UTC);return new PaymentQueryJobs(jdbc,later,new PaymentTransitions(jdbc,later));}
    long attempt(String order){return jdbc.queryForObject("SELECT pa.id FROM payment_attempts pa JOIN orders o ON o.id=pa.order_id WHERE o.public_id=?",Long.class,order);}
    @Test void newScopeExcludesLegacyAndSurvivesWorkerRecreation(){
        add(member);var old=checkout.checkout(member,input(checkout.preview(member,1)));long boundary=attempt(old.order_id());
        add(other);var fresh=checkout.checkout(other,input(checkout.preview(other,1)));
        assertThat(jobs(299).candidatesAfterAttempt(boundary,10)).isEmpty();
        assertThat(jobs(300).candidatesAfterAttempt(boundary,10)).extracting(PaymentQueryJobs.Candidate::attempt).containsExactly(attempt(fresh.order_id()));
        var selected=jobs(300).candidatesAfterAttempt(boundary,10).get(0);var claim=jobs(300).claim(selected).orElseThrow();
        assertThat(jobs(301).candidatesAfterAttempt(boundary,10)).isEmpty();
        assertThat(jobs(390).candidatesAfterAttempt(boundary,10)).containsExactly(selected);
        assertThat(jdbc.queryForObject("SELECT attempts FROM payment_query_jobs WHERE attempt_id=?",Long.class,boundary)).isZero();
        assertThat(jobs(390).finish(claim,null,"VNPAY_QUERY_TIMEOUT")).isFalse();
    }
    @Test void memberAndAdminAreRefusedBeforeNewHoldWhenCallbackIsOffline()throws Exception{
        var gateway=mock(CheckoutPaymentGateway.class);
        doThrow(new CheckoutRequestException(503,"PAYMENT_TEMPORARILY_UNAVAILABLE","Thanh toán tạm chưa sẵn sàng.")).when(gateway).requireConfigured();
        @SuppressWarnings("unchecked") ObjectProvider<CheckoutPaymentGateway> provider=mock(ObjectProvider.class);when(provider.getIfAvailable()).thenReturn(gateway);
        // Direct authenticated principal injection; full security is checked separately using mvc.
        var controller=new CheckoutController(checkout,provider);
        for(var actor:List.of(member,admin)){
            add(actor);var quote=checkout.preview(actor,1);var input=input(quote);var before=counts();
            var request=new org.springframework.mock.web.MockHttpServletRequest();request.setContentType("application/json");
            request.setContent(json.writeValueAsBytes(Map.of("quote_id",input.quoteId(),"cart_version",input.cartVersion(),"checkout_key",input.checkoutKey(),"recipient_name","Synthetic","recipient_phone","0000000000","recipient_address","Fixture")));
            assertThatThrownBy(()->controller.create(actor,request)).isInstanceOfSatisfying(CheckoutRequestException.class,e->assertThat(e.code()).isEqualTo("PAYMENT_TEMPORARILY_UNAVAILABLE"));
            assertThat(counts()).isEqualTo(before);assertThat(reserved()).isZero();
        }
        verify(gateway,times(2)).requireConfigured();
    }
    @Test void readinessRequiresLoginAndDoesNotMutateBusinessState()throws Exception{
        var before=counts();mvc.perform(get("/api/payments/readiness")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/payments/readiness").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(member))).andExpect(status().isOk()).andExpect(jsonPath("$.data.ready").value(false));
        mvc.perform(get("/api/payments/readiness").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user(admin))).andExpect(status().isOk());
        assertThat(counts()).isEqualTo(before);
    }
}
