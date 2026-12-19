package thesis.webplatform;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import thesis.webplatform.catalog.CatalogReadService;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Committed synthetic fixtures only in thesis_web_test; no AI/provider/real catalog activation. */
@SpringBootTest
@ActiveProfiles("db-test")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE,printOnlyOnFailure=false)
class CartIT {
    @Autowired CartService carts;
    @Autowired CatalogReadService catalog;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder passwords;
    @Autowired PlatformTransactionManager transactions;
    final List<Long> accountIds=new ArrayList<>(),productIds=new ArrayList<>(),fxIds=new ArrayList<>();
    final List<String> guestHashes=new ArrayList<>();
    CartOwner member,other,admin;
    Map<String,Object> prior;
    long generation,category;
    String product,second;
    @BeforeEach void fixture(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        prior=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        member=account(false);other=account(false);admin=account(true);
        String categoryId=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO categories(public_id,name,normalized_path,path_hash,state,source,created_by,created_at,updated_at) VALUES(?,'Synthetic cart category','Synthetic',?,'ACTIVE','ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",categoryId,categoryId.replace("-","")+"a".repeat(32),member.account().id());
        category=jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,categoryId);
        String gen=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),2,'W14_SYNTHETIC',UTC_TIMESTAMP(6))",gen,"a".repeat(64));
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,gen);
        jdbc.update("INSERT INTO generation_categories(generation_id,category_id) VALUES(?,?)",generation,category);
        product=product();second=product();
        jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
    }
    private CartOwner account(boolean admin){String email="w14-"+UUID.randomUUID()+"@example.invalid";var now=LocalDateTime.now(ZoneOffset.UTC);var a=Account.register(email,email,"Synthetic cart owner","not-for-login",now);a.verifyEmail(now);if(admin)a.changeAccess(Account.Role.ADMIN,false,now);a=accounts.saveAndFlush(a);accountIds.add(a.getId());return new CartOwner(new AccountPrincipal(a),null);}
    private String product(){String id=UUID.randomUUID().toString();jdbc.update("INSERT INTO products(product_id,source,created_by,created_at,updated_at) VALUES(?,'ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,member.account().id());long p=jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,id);productIds.add(p);
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,attributes,pricing_mode,fixed_price_vnd,actor_id,created_at) VALUES(?,1,?,'Synthetic cart <script> title',JSON_OBJECT(),'FIXED_VND',25000,?,UTC_TIMESTAMP(6))",p,category,member.account().id());long r=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=?",Long.class,p);
        jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",r,p);jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved) VALUES(?,10,0)",p);jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,sellable) VALUES(?,?,?,25000,TRUE)",generation,p,r);return id;}
    private CartOwner guest(){String hash=UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-","");guestHashes.add(hash);carts.createGuest(hash);return new CartOwner(null,hash);}
    private CartInput.Add add(String id,long qty){return new CartInput.Add(UUID.randomUUID().toString(),id,qty);}
    private long id(CartOwner owner){return jdbc.queryForObject("SELECT id FROM carts WHERE active_owner_key=?",Long.class,scope(owner));}
    private String scope(CartOwner owner){return owner.account()!=null?"MEMBER:"+owner.account().id():"GUEST:"+jdbc.queryForObject("SELECT id FROM guest_carts WHERE token_hash=?",Long.class,owner.guestHash());}
    private void error(String code,Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(CartRequestException.class,e->assertThat(e.code()).isEqualTo(code));}
    private long stock(String id){return jdbc.queryForObject("SELECT on_hand FROM inventory i JOIN products p ON p.id=i.product_id WHERE p.product_id=?",Long.class,id);}
    @Test void addReplayPrecedesGateAndConflictingPayloadRollsBack(){
        var input=add(product,2);var first=carts.add(member,input);assertThat(first.quantity()).isEqualTo("2");jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");
        assertThat(carts.add(member,input)).isEqualTo(first);error("OPERATION_KEY_CONFLICT",()->carts.add(member,new CartInput.Add(input.operationKey(),product,3)));
        assertThat(carts.view(member).items()).hasSize(1);assertThat(stock(product)).isEqualTo(10);assertThat(jdbc.queryForObject("SELECT SUM(reserved) FROM inventory",Long.class)).isZero();
    }
    @Test void setRemoveStaleVersionAndNoopPreserveData(){
        carts.add(member,add(product,2));assertThat(carts.set(member,product,new CartInput.SetQuantity(2,1)).changed()).isFalse();carts.set(member,product,new CartInput.SetQuantity(3,1));
        error("CART_VERSION_CONFLICT",()->carts.set(member,product,new CartInput.SetQuantity(4,1)));assertThat(carts.view(member).items().get(0).quantity()).isEqualTo("3");
        carts.remove(member,product,2);assertThat(carts.view(member).items()).isEmpty();assertThat(carts.view(member).cart_version()).isEqualTo("3");
    }
    @Test void foreignOwnerAndAdminDoNotReadOrMutateAnotherCart(){
        carts.add(member,add(product,2));assertThat(carts.view(other).items()).isEmpty();assertThat(carts.view(admin).items()).isEmpty();
        error("CART_ITEM_NOT_FOUND",()->carts.remove(admin,product,0));error("CART_ITEM_NOT_FOUND",()->carts.set(other,product,new CartInput.SetQuantity(1,0)));
        assertThat(carts.view(member).items().get(0).quantity()).isEqualTo("2");
    }
    @Test void mergeAddsExactlyOnceAndLateAddRetryUsesPromotedReceipt(){
        var guest=guest();var input=add(product,3);carts.add(guest,input);carts.add(member,add(product,2));
        assertThat(carts.merge(member.account(),guest.guestHash()).transferred()).isTrue();assertThat(carts.merge(member.account(),guest.guestHash()).transferred()).isFalse();
        carts.add(member,input);assertThat(carts.view(member).items().get(0).quantity()).isEqualTo("5");error("GUEST_CART_EXPIRED",()->carts.view(guest));
        assertThat(jdbc.queryForObject("SELECT quantity FROM cart_items ci JOIN carts c ON c.id=ci.cart_id WHERE c.state='MERGED' AND c.guest_cart_id=(SELECT id FROM guest_carts WHERE token_hash=?)",Long.class,guest.guestHash())).isEqualTo(3);
        assertThat(stock(product)).isEqualTo(10);
    }
    @Test void mergeRetainsDisabledAndInsufficientLinesForExplicitRepair(){
        var guest=guest();carts.add(guest,add(product,6));carts.add(member,add(product,6));carts.add(guest,add(second,1));
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",second);carts.merge(member.account(),guest.guestHash());var view=carts.view(member);
        assertThat(view.items()).hasSize(2).allMatch(l->l.issue()!=null);assertThat(view.ready()).isFalse();assertThat(view.total_vnd()).isNull();assertThat(view.items()).anyMatch(l->l.quantity().equals("12"));assertThat(stock(product)).isEqualTo(10);
    }
    @Test void mergeOverflowRollsBackBothCartsAndReceipt(){
        var guest=guest();carts.add(guest,add(product,1));carts.add(member,add(product,1));jdbc.update("UPDATE cart_items SET quantity=? WHERE cart_id=?",Long.MAX_VALUE,id(member));
        error("QUANTITY_OVERFLOW",()->carts.merge(member.account(),guest.guestHash()));assertThat(carts.view(guest).items().get(0).quantity()).isEqualTo("1");assertThat(carts.view(member).items().get(0).quantity()).isEqualTo(Long.toString(Long.MAX_VALUE));assertThat(carts.view(member).cart_version()).isEqualTo("1");
    }
    @Test void twoTransactionsMergeSameGuestOnlyOnce() throws Exception {
        var guest=guest();carts.add(guest,add(product,3));var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var a=pool.submit(()->{start.await();return carts.merge(member.account(),guest.guestHash());});var b=pool.submit(()->{start.await();return carts.merge(other.account(),guest.guestHash());});start.countDown();assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)).stream().filter(CartService.Merge::transferred).count()).isEqualTo(1);
            long quantity=jdbc.queryForObject("SELECT SUM(ci.quantity) FROM cart_items ci JOIN carts c ON c.id=ci.cart_id WHERE c.account_id IN (?,?)",Long.class,member.account().id(),other.account().id());assertThat(quantity).isEqualTo(3);
        }finally{pool.shutdownNow();}
    }
    @Test void concurrentAddWithSameKeyCreatesOneLineAndReceipt() throws Exception {
        var input=add(product,2);var start=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);
        try{var a=pool.submit(()->{start.await();return carts.add(member,input);});var b=pool.submit(()->{start.await();return carts.add(member,input);});start.countDown();assertThat(a.get(10,TimeUnit.SECONDS)).isEqualTo(b.get(10,TimeUnit.SECONDS));assertThat(carts.view(member).items().get(0).quantity()).isEqualTo("2");assertThat(carts.view(member).cart_version()).isEqualTo("1");}finally{pool.shutdownNow();}
    }
    @Test void ttlBoundaryAndIdleRenewalAreIndependentOfRetention(){
        var guest=guest();var instant=Instant.parse("2026-10-09T00:00:00Z");var end=LocalDateTime.ofInstant(instant,ZoneOffset.UTC);
        jdbc.update("UPDATE guest_carts SET last_used_at=?,expires_at=? WHERE token_hash=?",end.minusDays(7),end,guest.guestHash());
        var fixed=new CartService(jdbc,catalog,json,Clock.fixed(instant,ZoneOffset.UTC));var tx=new TransactionTemplate(transactions);
        error("GUEST_CART_EXPIRED",()->tx.execute(s->fixed.view(guest)));assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM guest_carts WHERE token_hash=?",Long.class,guest.guestHash())).isEqualTo(1);
        var before=new CartService(jdbc,catalog,json,Clock.fixed(instant.minusNanos(1000),ZoneOffset.UTC));tx.execute(s->before.view(guest));
        assertThat(jdbc.queryForObject("SELECT expires_at FROM guest_carts WHERE token_hash=?",LocalDateTime.class,guest.guestHash())).isEqualTo(end.minusNanos(1000).plusDays(7));
    }
    @Test void sameNumericOwnerIdsHaveSeparateNamespaces(){
        long number=member.account().id();String hash=UUID.randomUUID().toString().replace("-","")+"b".repeat(32);guestHashes.add(hash);
        jdbc.update("INSERT INTO guest_carts(id,token_hash,last_used_at,expires_at) VALUES(?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)+INTERVAL 7 DAY)",number,hash);
        var guest=new CartOwner(null,hash);carts.add(guest,add(product,1));carts.add(member,add(product,2));assertThat(id(guest)).isNotEqualTo(id(member));assertThat(scope(guest)).isEqualTo("GUEST:"+number);assertThat(carts.view(guest).items().get(0).quantity()).isEqualTo("1");
    }
    @Test void stockDisableGateAndOuterRollbackNeverPartiallyAdd(){
        error("INSUFFICIENT_STOCK",()->carts.add(member,add(product,11)));assertThat(carts.view(member).items()).isEmpty();
        var tx=new TransactionTemplate(transactions);tx.execute(s->{carts.add(member,add(product,1));s.setRollbackOnly();return null;});assertThat(carts.view(member).items()).isEmpty();
        jdbc.update("UPDATE products SET immediate_disabled=TRUE WHERE product_id=?",product);error("PRODUCT_UNAVAILABLE",()->carts.add(member,add(product,1)));assertThat(stock(product)).isEqualTo(10);
    }
    @Test void accountRevisionRevocationBlocksCurrentCartOwner(){carts.add(member,add(product,1));jdbc.update("UPDATE accounts SET security_revision=security_revision+1 WHERE id=?",member.account().id());error("SESSION_EXPIRED",()->carts.view(member));}
    @Test void httpStrictJsonCsrfOwnershipAndNoStore() throws Exception {
        mvc.perform(get("/cart")).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(get("/api/cart").with(user(member.account()))).andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
        mvc.perform(post("/api/cart/items").with(user(member.account())).contentType("application/json").content("{}")).andExpect(status().isForbidden());
        for(String body:new String[]{"{\"quantity\":1,\"expected_cart_version\":0,\"owner\":1}","{\"quantity\":1,\"quantity\":2,\"expected_cart_version\":0}","{\"quantity\":1,\"expected_cart_version\":0} {}","{\"quantity\":1.0,\"expected_cart_version\":0}"})mvc.perform(patch("/api/cart/items/"+product).with(user(member.account())).with(csrf().asHeader()).contentType("application/json").content(body)).andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/cart/items").with(user(member.account())).with(csrf().asHeader()).contentType("application/json").content("a".repeat(4097))).andExpect(status().isContentTooLarge());
        mvc.perform(post("/api/cart/items").with(user(member.account())).with(csrf().asHeader()).contentType("text/plain").content("{}")).andExpect(status().isUnsupportedMediaType());
        mvc.perform(get("/api/cart?account_id="+member.account().id()).with(user(admin.account()))).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/cart/"+member.account().id()).with(user(admin.account()))).andExpect(status().isForbidden());
    }
    @Test void guestHttpCookieMergeOnRealAuthenticationAndGuestChatNotAdopted() throws Exception {
        var response=mvc.perform(get("/api/cart")).andExpect(status().isOk()).andReturn().getResponse();String raw=response.getHeader("Set-Cookie");String value=raw.substring(raw.indexOf('=')+1,raw.indexOf(';'));var cookie=new Cookie(CartCookie.NAME,value);
        var req=new MockHttpServletRequest();req.setCookies(cookie);String hash=CartCookie.readHash(req);guestHashes.add(hash);var guest=new CartOwner(null,hash);carts.add(guest,add(product,2));
        String temporary="Synthetic-password-8";jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",passwords.encode(temporary),member.account().id());
        var session=new MockHttpSession();session.setAttribute("unrelated-guest-chat-marker","synthetic-session-only");
        mvc.perform(post("/auth/login").session(session).cookie(cookie).with(csrf()).param("email",member.account().getUsername()).param("password",temporary)).andExpect(status().isFound()).andExpect(redirectedUrl("/cart")).andExpect(header().string("Set-Cookie",org.hamcrest.Matchers.containsString("Max-Age=0")));
        assertThat(carts.view(member).items().get(0).quantity()).isEqualTo("2");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM conversations WHERE account_id=?",Long.class,member.account().id())).isZero();
    }
    @Test void currentFxExpiryDoesNotDropMixedCartAndFixedPriceRemainsValid(){
        carts.add(member,add(product,1));carts.add(member,add(second,1));String fx=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,fetched_at,response_hash,state) VALUES(?,'W14_SYNTHETIC','USD','VND',25000,UTC_TIMESTAMP(6)-INTERVAL 73 HOUR,UTC_TIMESTAMP(6),?,'VALIDATED')",fx,"c".repeat(64));long key=jdbc.queryForObject("SELECT id FROM fx_snapshots WHERE public_id=?",Long.class,fx);fxIds.add(key);
        jdbc.update("UPDATE product_revisions r JOIN products p ON p.desired_revision_id=r.id SET r.pricing_mode='USD_DERIVED',r.source_price_usd=1,r.fixed_price_vnd=NULL WHERE p.product_id=?",second);
        jdbc.update("UPDATE generation_products gp JOIN products p ON p.id=gp.product_id SET gp.fx_snapshot_id=? WHERE gp.generation_id=? AND p.product_id=?",key,generation,second);
        var view=carts.view(member);assertThat(view.items()).hasSize(2);assertThat(view.items()).anyMatch(l->l.product_id().equals(product)&&l.card()!=null&&l.card().effective_price_vnd().equals("25000")&&l.issue()==null);assertThat(view.items()).anyMatch(l->l.product_id().equals(second)&&l.issue()!=null);assertThat(view.total_vnd()).isNull();
        error("PRODUCT_UNAVAILABLE",()->carts.set(member,second,new CartInput.SetQuantity(2,2)));jdbc.update("UPDATE publication_control SET state='ERROR' WHERE id=1");carts.remove(member,second,2);assertThat(carts.view(member).items()).hasSize(1);
    }
    @Test void failedLoginMergePreservesCookieBothCartsAndVisibleRetryNotice() throws Exception {
        var response=mvc.perform(get("/api/cart")).andReturn().getResponse();String raw=response.getHeader("Set-Cookie");var cookie=new Cookie(CartCookie.NAME,raw.substring(raw.indexOf('=')+1,raw.indexOf(';')));var request=new MockHttpServletRequest();request.setCookies(cookie);String hash=CartCookie.readHash(request);guestHashes.add(hash);var guest=new CartOwner(null,hash);carts.add(guest,add(product,1));carts.add(member,add(product,1));jdbc.update("UPDATE cart_items SET quantity=? WHERE cart_id=?",Long.MAX_VALUE,id(member));
        String temporary="Synthetic-password-8";jdbc.update("UPDATE accounts SET password_hash=? WHERE id=?",passwords.encode(temporary),member.account().id());var session=new MockHttpSession();
        mvc.perform(post("/auth/login").session(session).cookie(cookie).with(csrf()).param("email",member.account().getUsername()).param("password",temporary)).andExpect(status().isFound()).andExpect(redirectedUrl("/cart")).andExpect(header().doesNotExist("Set-Cookie"));
        assertThat(session.getAttribute(CartLoginSuccessHandler.NOTICE)).isNotNull();assertThat(carts.view(guest).items().get(0).quantity()).isEqualTo("1");assertThat(carts.view(member).items().get(0).quantity()).isEqualTo(Long.toString(Long.MAX_VALUE));
    }
    @AfterEach void cleanup(){
        if(prior!=null)jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",prior.get("state"),prior.get("active_generation_id"),prior.get("switching_job_id"),prior.get("revision"));
        for(String hash:guestHashes){var ids=jdbc.queryForList("SELECT id FROM guest_carts WHERE token_hash=?",Long.class,hash);for(long guest:ids){jdbc.update("DELETE FROM client_operations WHERE owner_scope=? AND kind='CART_ADD'","GUEST:"+guest);jdbc.update("DELETE ci FROM cart_items ci JOIN carts c ON c.id=ci.cart_id WHERE c.guest_cart_id=?",guest);jdbc.update("DELETE FROM carts WHERE guest_cart_id=?",guest);jdbc.update("DELETE FROM guest_carts WHERE id=?",guest);}}
        for(long account:accountIds){jdbc.update("DELETE FROM client_operations WHERE owner_scope=? AND kind='CART_ADD'","MEMBER:"+account);jdbc.update("DELETE ci FROM cart_items ci JOIN carts c ON c.id=ci.cart_id WHERE c.account_id=?",account);jdbc.update("DELETE FROM carts WHERE account_id=?",account);}
        jdbc.update("DELETE FROM generation_products WHERE generation_id=?",generation);jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",generation);jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);
        for(long product:productIds){jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",product);jdbc.update("DELETE FROM inventory WHERE product_id=?",product);jdbc.update("DELETE FROM product_revisions WHERE product_id=?",product);jdbc.update("DELETE FROM products WHERE id=?",product);}
        for(long fx:fxIds)jdbc.update("DELETE FROM fx_snapshots WHERE id=?",fx);
        if(category!=0)jdbc.update("DELETE FROM categories WHERE id=?",category);for(long account:accountIds)jdbc.update("DELETE FROM accounts WHERE id=?",account);
    }
}
