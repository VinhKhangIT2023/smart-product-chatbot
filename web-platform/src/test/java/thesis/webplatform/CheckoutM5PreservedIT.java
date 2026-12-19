package thesis.webplatform;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.checkout.*;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Current SQL regression beside retained M1. Every test rolls back; no publication
 * fixture/reset, committed synthetic account, cleanup, provider or dev mutation. */
@SpringBootTest @ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
@Transactional
class CheckoutM5PreservedIT {
    @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper json; @Autowired AccountRepository accounts; @Autowired MockMvc mvc;
    CheckoutService checkout; CartService carts; PaymentTransitions payments;
    AccountPrincipal member,other,admin; String product; Instant at; Clock clock; List<Long> baseline;
    @BeforeEach void fixture(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        baseline=counts();
        var source=jdbc.queryForObject("SELECT f.source_updated_at FROM publication_control pc JOIN catalog_generations g ON g.id=pc.active_generation_id JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE pc.id=1 AND pc.state='AVAILABLE'",(r,n)->r.getObject(1,LocalDateTime.class));
        at=source.toInstant(ZoneOffset.UTC).plusSeconds(3600);clock=Clock.fixed(at,ZoneOffset.UTC);
        payments=new PaymentTransitions(jdbc,clock);checkout=new CheckoutService(jdbc,json,clock,payments);
        carts=new CartService(jdbc,new CatalogReadService(jdbc,json,clock),json,clock,payments);
        member=actor("MEMBER");other=actor("MEMBER");admin=actor("ADMIN");
        product=jdbc.queryForObject("SELECT p.product_id FROM publication_control pc JOIN generation_products gp ON gp.generation_id=pc.active_generation_id JOIN products p ON p.id=gp.product_id JOIN inventory i ON i.product_id=p.id WHERE gp.sellable=TRUE AND p.immediate_disabled=FALSE AND i.on_hand-i.reserved>=2 ORDER BY p.id LIMIT 1",String.class);
    }
    AccountPrincipal actor(String role){
        String id=UUID.randomUUID().toString(),email=id+"@example.invalid";
        jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,email_verified_at,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'M5 rollback fixture','not-a-login-password',?,UTC_TIMESTAMP(6),FALSE,FALSE,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,email,email,role);
        return new AccountPrincipal(accounts.findByEmailLogin(email).orElseThrow());
    }
    List<Long> counts(){return List.of("accounts","carts","cart_items","checkout_quotes","orders","order_items","stock_reservations","reservation_items","payment_attempts","payment_events","payment_query_jobs","stock_movements","client_operations").stream().map(t->jdbc.queryForObject("SELECT COUNT(*) FROM "+t,Long.class)).toList();}
    @AfterTransaction void retainedRowsUnchanged(){assertThat(counts()).isEqualTo(baseline);assertThat(jdbc.queryForObject("SELECT SUM(reserved) FROM inventory",Long.class)).isZero();}
    void add(AccountPrincipal a){carts.add(new CartOwner(a,null),new CartInput.Add(UUID.randomUUID().toString(),product,1));}
    CheckoutInput input(CheckoutService.QuoteView q){return new CheckoutInput(UUID.randomUUID().toString(),Long.parseLong(q.cart_version()),q.quote_id(),"Synthetic M5","0000000000","Synthetic address, no delivery");}
    void error(String code,Runnable run){assertThatThrownBy(run::run).isInstanceOfSatisfying(CheckoutRequestException.class,e->assertThat(e.code()).isEqualTo(code));}
    long reserved(){return jdbc.queryForObject("SELECT reserved FROM inventory i JOIN products p ON p.id=i.product_id WHERE p.product_id=?",Long.class,product);}
    @Test void checkoutSnapshotReplayConflictAndConsumedQuoteNeverHoldTwice(){
        add(member);var q=checkout.preview(member,1);var request=input(q);var o=checkout.checkout(member,request);
        assertThat(o.amount_vnd()).isEqualTo(q.total_vnd());assertThat(o.expires_at()).isEqualTo(at.plusSeconds(900).toString());
        assertThat(reserved()).isEqualTo(1);assertThat(carts.view(new CartOwner(member,null)).items()).isEmpty();
        assertThat(checkout.replay(member,request)).contains(o);
        error("CHECKOUT_CONFLICT",()->checkout.replay(member,new CheckoutInput(request.checkoutKey(),1,q.quote_id(),"Changed synthetic","0000000000","Synthetic address")));
        error("CART_CHANGED",()->checkout.checkout(member,input(q)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE account_id=?",Long.class,member.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_attempts pa JOIN orders o ON o.id=pa.order_id WHERE o.account_id=?",Long.class,member.id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT consumed_order_id IS NOT NULL FROM checkout_quotes WHERE public_id=?",Boolean.class,q.quote_id())).isTrue();
    }
    @Test void cancelAndExplicitReAddOnceKeepCurrentCartPrice(){
        add(member);var o=checkout.checkout(member,input(checkout.preview(member,1)));
        assertThat(payments.cancel(member.id(),o.order_id()).accepted()).isTrue();assertThat(reserved()).isZero();
        assertThat(payments.cancel(member.id(),o.order_id()).accepted()).isFalse();
        assertThat(carts.view(new CartOwner(member,null)).items()).isEmpty();
        String key=UUID.randomUUID().toString();var first=carts.reAdd(member,o.order_id(),key);
        assertThat(first.accepted()).isTrue();assertThat(first.cart().items().get(0).quantity()).isEqualTo("1");
        assertThat(carts.reAdd(member,o.order_id(),key).receipt()).isEqualTo(first.receipt());
        assertThat(reserved()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM stock_movements WHERE order_id=(SELECT id FROM orders WHERE public_id=?)",Long.class,o.order_id())).isEqualTo(2);
    }
    @Test void controlledDeadlineBoundaryExpiresAndReplaysWithoutDoubleRelease(){
        add(member);var request=input(checkout.preview(member,1));var o=checkout.checkout(member,request);
        assertThat(carts.reAdd(member,o.order_id(),UUID.randomUUID().toString()).code()).isEqualTo("ORDER_READD_NOT_ALLOWED");
        var before=new PaymentTransitions(jdbc,Clock.fixed(at.plusSeconds(899),ZoneOffset.UTC));
        assertThat(before.readAndExpire(member.id(),o.order_id()).paymentState()).isEqualTo("PENDING");
        var deadline=new PaymentTransitions(jdbc,Clock.fixed(at.plusSeconds(900),ZoneOffset.UTC));
        assertThat(deadline.cancel(member.id(),o.order_id()).accepted()).isFalse();
        assertThat(deadline.readAndExpire(member.id(),o.order_id()).paymentState()).isEqualTo("EXPIRED");
        var replay=new CheckoutService(jdbc,json,Clock.fixed(at.plusSeconds(901),ZoneOffset.UTC),deadline);
        assertThat(replay.replay(member,request).orElseThrow().payment_state()).isEqualTo("EXPIRED");
        assertThat(reserved()).isZero();assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_key=?",Long.class,"EXPIRY:"+o.order_id())).isEqualTo(1);
    }
    @Test void foreignMemberAndAdminCannotReadCancelReAddOrConsumeQuote(){
        add(member);add(other);add(admin);var q=checkout.preview(member,1);
        error("QUOTE_NOT_FOUND",()->checkout.checkout(other,input(q)));error("QUOTE_NOT_FOUND",()->checkout.checkout(admin,input(q)));
        var o=checkout.checkout(member,input(q));
        for(var foreign:List.of(other,admin)){
            error("ORDER_NOT_FOUND",()->payments.readAndExpire(foreign.id(),o.order_id()));
            error("ORDER_NOT_FOUND",()->payments.cancel(foreign.id(),o.order_id()));
            error("ORDER_NOT_FOUND",()->carts.reAdd(foreign,o.order_id(),UUID.randomUUID().toString()));
        }
        assertThat(reserved()).isEqualTo(1);
    }
    @Test void disabledGatewayAndStrictHttpFailBeforeOrderOrHold() throws Exception {
        String request="{\"checkout_key\":\""+UUID.randomUUID()+"\",\"quote_id\":\""+UUID.randomUUID()+"\",\"cart_version\":0,\"recipient_name\":\"Synthetic\",\"recipient_phone\":\"0000000000\",\"recipient_address\":\"Synthetic\"}";
        var before=counts();
        mvc.perform(post("/api/checkouts").with(user(member)).with(csrf().asHeader()).contentType("application/json").content(request)).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("PAYMENT_NOT_CONFIGURED"));
        mvc.perform(post("/api/checkouts").with(user(member)).contentType("application/json").content(request)).andExpect(status().isForbidden());
        mvc.perform(post("/api/checkouts").with(user(member)).with(csrf().asHeader()).contentType("application/json").content(request+"{}")).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/checkouts").with(user(member)).with(csrf().asHeader()).contentType("application/json").content(request.replace("\"cart_version\":0","\"cart_version\":0,\"cart_version\":0"))).andExpect(status().isUnprocessableEntity());
        assertThat(counts()).isEqualTo(before);assertThat(reserved()).isZero();
    }
}
