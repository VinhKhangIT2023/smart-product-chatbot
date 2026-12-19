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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import thesis.webplatform.catalog.CatalogReadService;
import thesis.webplatform.checkout.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Rollback-only cart/preview regression beside retained M1 data. No publication reset,
 * importer, cleanup, order, reservation or provider. Synthetic owners are never runtime proof. */
@SpringBootTest @ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
@Transactional
class CartM4PreservedIT {
    @Autowired JdbcTemplate jdbc; @Autowired ObjectMapper json; @Autowired MockMvc mvc;
    @Autowired AccountRepository accounts;
    CartService carts; CheckoutService checkout;
    AccountPrincipal member,other,admin;
    long generation; String version,product; Instant source;
    List<Long> noReserveBefore;
    @BeforeEach void fixture(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        var published=jdbc.queryForMap("SELECT pc.state,g.id,g.public_id,f.source_updated_at FROM publication_control pc JOIN catalog_generations g ON g.id=pc.active_generation_id JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE pc.id=1");
        assertThat(published.get("state")).isEqualTo("AVAILABLE");
        generation=((Number)published.get("id")).longValue(); version=(String)published.get("public_id");
        source=jdbc.queryForObject("SELECT f.source_updated_at FROM catalog_generations g JOIN fx_snapshots f ON f.id=g.fx_snapshot_id WHERE g.id=?",(r,n)->r.getObject(1,LocalDateTime.class),generation).toInstant(ZoneOffset.UTC);
        // Retained FX is historical. A labeled controlled clock tests eligibility without renewing it.
        var clock=Clock.fixed(source.plusSeconds(3600),ZoneOffset.UTC);
        carts=new CartService(jdbc,new CatalogReadService(jdbc,json,clock),json,clock);
        checkout=new CheckoutService(jdbc,json,clock);
        member=actor("MEMBER");other=actor("MEMBER");admin=actor("ADMIN");
        product=jdbc.queryForObject("SELECT p.product_id FROM generation_products gp JOIN products p ON p.id=gp.product_id JOIN inventory i ON i.product_id=p.id JOIN product_revisions r ON r.id=gp.revision_id WHERE gp.generation_id=? AND gp.sellable=TRUE AND p.immediate_disabled=FALSE AND r.pricing_mode='USD_DERIVED' AND i.on_hand-i.reserved>=3 ORDER BY p.id LIMIT 1",String.class,generation);
        noReserveBefore=noReserve();
    }
    private AccountPrincipal actor(String role){
        String id=UUID.randomUUID().toString(),email=id+"@example.invalid";
        jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,email_verified_at,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'M4 rollback fixture','not-a-login-password',?,UTC_TIMESTAMP(6),FALSE,FALSE,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,email,email,role);
        return new AccountPrincipal(accounts.findByEmailLogin(email).orElseThrow());
    }
    private CartOwner owner(AccountPrincipal a){return new CartOwner(a,null);}
    private CartInput.Add add(long q){return new CartInput.Add(UUID.randomUUID().toString(),product,q);}
    private long cart(AccountPrincipal a){return jdbc.queryForObject("SELECT id FROM carts WHERE account_id=? AND state='ACTIVE'",Long.class,a.id());}
    private List<Long> noReserve(){return List.of("orders","stock_reservations","reservation_items","payment_attempts","payment_events","stock_movements").stream().map(t->jdbc.queryForObject("SELECT COUNT(*) FROM "+t,Long.class)).toList();}
    private void cartError(String code,Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(CartRequestException.class,e->assertThat(e.code()).isEqualTo(code));}
    private void previewError(String code,Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(CheckoutRequestException.class,e->assertThat(e.code()).isEqualTo(code));}
    @AfterEach void noOrderOrReserve(){assertThat(noReserve()).isEqualTo(noReserveBefore);assertThat(jdbc.queryForObject("SELECT SUM(reserved) FROM inventory",Long.class)).isZero();}

    @Test void addReplayStaleUpdateRemovePreserveReceiptAndNoReserve(){
        var input=add(1);var first=carts.add(owner(member),input);
        carts.set(owner(member),product,new CartInput.SetQuantity(2,1));
        assertThat(carts.add(owner(member),input)).isEqualTo(first);
        cartError("OPERATION_KEY_CONFLICT",()->carts.add(owner(member),new CartInput.Add(input.operationKey(),product,2)));
        cartError("CART_VERSION_CONFLICT",()->carts.set(owner(member),product,new CartInput.SetQuantity(2,1)));
        assertThat(carts.view(owner(member)).items().get(0).quantity()).isEqualTo("2");
        carts.remove(owner(member),product,2);
        assertThat(carts.view(owner(member)).items()).isEmpty();
        assertThat(carts.view(owner(member)).cart_version()).isEqualTo("3");
    }
    @Test void retainedUsdPreviewUsesExactServerMoneyGenerationAndSourceDeadline(){
        carts.add(owner(member),add(2));var q=checkout.preview(member,1);
        assertThat(q.generation_id()).isEqualTo(version);
        assertThat(q.valid_until()).isEqualTo(source.plusSeconds(72*3600).toString());
        var line=q.items().get(0);
        assertThat(line.fx_snapshot_id()).isNotNull();
        assertThat(new BigDecimal(line.unit_price_vnd()).multiply(BigDecimal.valueOf(2))).isEqualByComparingTo(line.line_total_vnd());
        assertThat(q.total_vnd()).isEqualTo(line.line_total_vnd());
        assertThat(jdbc.queryForObject("SELECT consumed_order_id IS NULL FROM checkout_quotes WHERE public_id=? AND account_id=?",Boolean.class,q.quote_id(),member.id())).isTrue();
        previewError("CART_CHANGED",()->checkout.preview(member,0));
        assertThat(carts.view(owner(member)).cart_version()).isEqualTo("1");
    }
    @Test void mergeCopiesLateAddReceiptOnceAndOverflowPreservesSource(){
        String hash=UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-","");
        var guest=new CartOwner(null,hash);carts.createGuest(hash);var input=add(1);carts.add(guest,input);carts.add(owner(member),add(1));
        assertThat(carts.merge(member,hash).transferred()).isTrue();
        assertThat(carts.merge(member,hash).transferred()).isFalse();
        carts.add(owner(member),input);
        assertThat(carts.view(owner(member)).items().get(0).quantity()).isEqualTo("2");
        cartError("GUEST_CART_EXPIRED",()->carts.view(guest));
        String secondHash="b".repeat(64);var second=new CartOwner(null,secondHash);carts.createGuest(secondHash);carts.add(second,add(1));
        jdbc.update("UPDATE cart_items SET quantity=? WHERE cart_id=?",Long.MAX_VALUE,cart(member));
        cartError("QUANTITY_OVERFLOW",()->carts.merge(member,secondHash));
        assertThat(carts.view(second).items().get(0).quantity()).isEqualTo("1");
        assertThat(jdbc.queryForObject("SELECT consumed_at IS NULL FROM guest_carts WHERE token_hash=?",Boolean.class,secondHash)).isTrue();
    }
    @Test void ownerCsrfStrictVersionAndForcedPasswordFailBeforeWrites() throws Exception {
        carts.add(owner(member),add(1));carts.view(owner(other));carts.view(owner(admin));
        cartError("CART_ITEM_NOT_FOUND",()->carts.remove(owner(admin),product,0));
        cartError("CART_ITEM_NOT_FOUND",()->carts.set(owner(other),product,new CartInput.SetQuantity(1,0)));
        mvc.perform(post("/api/checkouts/preview").with(user(member)).contentType("application/json").content("{\"cart_version\":1}" )).andExpect(status().isForbidden());
        mvc.perform(post("/api/checkouts/preview").with(csrf()).contentType("application/json").content("{\"cart_version\":1}" )).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/checkouts/preview").with(user(member)).with(csrf()).contentType("application/json").content("{\"cart_version\":1,\"account_id\":1}" )).andExpect(status().isUnprocessableEntity());
        mvc.perform(patch("/api/cart/items/"+product).with(user(member)).with(csrf()).contentType("application/json").content("{\"quantity\":1,\"expected_cart_version\":1,\"expected_cart_version\":1}" )).andExpect(status().isUnprocessableEntity());
        jdbc.update("UPDATE accounts SET must_change_password=TRUE WHERE id=?",member.id());
        previewError("SESSION_EXPIRED",()->checkout.preview(member,1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM checkout_quotes WHERE account_id=?",Long.class,member.id())).isZero();
    }
    @Test void changedStockDisabledAndExpiredFxRetainWholeCartAndRefusePreview(){
        carts.add(owner(member),add(2));
        jdbc.update("UPDATE inventory i JOIN products p ON p.id=i.product_id SET i.on_hand=1 WHERE p.product_id=?",product);
        assertThat(carts.view(owner(member)).items().get(0).quantity()).isEqualTo("2");
        assertThat(carts.view(owner(member)).total_vnd()).isNull();
        previewError("STOCK_SHORTAGE",()->checkout.preview(member,1));
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);
        previewError("PRODUCT_UNAVAILABLE",()->checkout.preview(member,1));
        jdbc.update("UPDATE products SET immediate_disabled=FALSE WHERE product_id=?",product);
        var late=new CheckoutService(jdbc,json,Clock.fixed(source.plusSeconds(72*3600+1),ZoneOffset.UTC));
        previewError("PRICE_UNAVAILABLE",()->late.preview(member,1));
        carts.remove(owner(member),product,1);
        assertThat(carts.view(owner(member)).items()).isEmpty();
    }
    @Test void guestSevenDayBoundaryExpiresWithoutDeletionOrMerge(){
        String hash="c".repeat(64);var guest=new CartOwner(null,hash);carts.createGuest(hash);carts.add(guest,add(1));
        jdbc.update("UPDATE guest_carts SET last_used_at=?,expires_at=? WHERE token_hash=?",LocalDateTime.ofInstant(source.minusSeconds(7*86400),ZoneOffset.UTC),LocalDateTime.ofInstant(source.plusSeconds(3600),ZoneOffset.UTC),hash);
        cartError("GUEST_CART_EXPIRED",()->carts.view(guest));
        assertThat(carts.merge(member,hash).consumed()).isFalse();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM guest_carts WHERE token_hash=?",Long.class,hash)).isEqualTo(1);
    }
    @Test void foreignQuoteCannotBeUsedByAnotherMemberOrAdminBeforeAnyHold(){
        carts.add(owner(member),add(1));carts.add(owner(other),add(1));carts.add(owner(admin),add(1));
        var q=checkout.preview(member,1);
        // No public quote-reading route exists. Test the ownership lookup in the core
        // inside this rollback fixture; never call POST /api/checkouts on dev.
        var request=new CheckoutInput(UUID.randomUUID().toString(),1,q.quote_id(),"Synthetic M4","0900000000","Synthetic test address");
        previewError("QUOTE_NOT_FOUND",()->checkout.checkout(other,request));
        previewError("QUOTE_NOT_FOUND",()->checkout.checkout(admin,request));
        assertThat(jdbc.queryForObject("SELECT consumed_order_id IS NULL FROM checkout_quotes WHERE public_id=?",Boolean.class,q.quote_id())).isTrue();
    }
}
