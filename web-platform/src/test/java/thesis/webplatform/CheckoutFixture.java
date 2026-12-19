package thesis.webplatform;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.*;
import thesis.webplatform.cart.*;
import thesis.webplatform.checkout.*;
import static org.assertj.core.api.Assertions.*;

/** Shared committed checkout fixtures. Every cleanup is scoped to IDs created in thesis_web_test. */
abstract class CheckoutFixture {
    @Autowired CheckoutService checkout;
    @Autowired CartService carts;
    @Autowired JdbcTemplate jdbc;
    @Autowired AccountRepository accounts;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    List<Long> accountIds=new ArrayList<>(),productIds=new ArrayList<>(),fxIds=new ArrayList<>();
    AccountPrincipal owner,other,admin;
    long generation,category;
    String product,second;
    Map<String,Object> prior;
    @BeforeEach void fixture(){
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        prior=jdbc.queryForMap("SELECT state,active_generation_id,switching_job_id,revision FROM publication_control WHERE id=1");
        owner=account(false);other=account(false);admin=account(true);
        String cat=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO categories(public_id,name,normalized_path,path_hash,state,source,created_by,created_at,updated_at) VALUES(?,'Synthetic checkout category','Synthetic',?,'ACTIVE','ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",cat,cat.replace("-","")+"a".repeat(32),owner.id());
        category=jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,cat);
        String gen=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),2,'W15_SYNTHETIC',UTC_TIMESTAMP(6))",gen,"a".repeat(64));
        generation=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,gen);
        jdbc.update("INSERT INTO generation_categories(generation_id,category_id) VALUES(?,?)",generation,category);
        product=product();second=product();jdbc.update("UPDATE publication_control SET state='AVAILABLE',active_generation_id=?,switching_job_id=NULL,revision=revision+1 WHERE id=1",generation);
    }
    protected AccountPrincipal account(boolean isAdmin){String email="w15-"+UUID.randomUUID()+"@example.invalid";var now=LocalDateTime.now(ZoneOffset.UTC);var a=Account.register(email,email,"Synthetic checkout owner","not-for-login",now);a.verifyEmail(now);if(isAdmin)a.changeAccess(Account.Role.ADMIN,false,now);a=accounts.saveAndFlush(a);accountIds.add(a.getId());return new AccountPrincipal(a);}
    protected String product(){String id=UUID.randomUUID().toString();jdbc.update("INSERT INTO products(product_id,source,created_by,created_at,updated_at) VALUES(?,'ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",id,owner.id());long p=jdbc.queryForObject("SELECT id FROM products WHERE product_id=?",Long.class,id);productIds.add(p);
        jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,attributes,pricing_mode,fixed_price_vnd,actor_id,created_at) VALUES(?,1,?,'Synthetic <script> checkout',JSON_OBJECT('color','Synthetic'),'FIXED_VND',25000,?,UTC_TIMESTAMP(6))",p,category,owner.id());long r=jdbc.queryForObject("SELECT id FROM product_revisions WHERE product_id=?",Long.class,p);
        jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",r,p);jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved) VALUES(?,10,0)",p);jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,sellable) VALUES(?,?,?,25000,TRUE)",generation,p,r);return id;}
    protected void add(AccountPrincipal a,String p,long quantity){carts.add(new CartOwner(a,null),new CartInput.Add(UUID.randomUUID().toString(),p,quantity));}
    protected CheckoutService.QuoteView quote(AccountPrincipal a){long v=Long.parseLong(carts.view(new CartOwner(a,null)).cart_version());return checkout.preview(a,v);}
    protected CheckoutInput input(CheckoutService.QuoteView q){return new CheckoutInput(UUID.randomUUID().toString(),Long.parseLong(q.cart_version()),q.quote_id(),"Synthetic recipient","0900000000","Synthetic demo address");}
    protected void error(String code,Runnable action){assertThatThrownBy(action::run).isInstanceOfSatisfying(CheckoutRequestException.class,e->assertThat(e.code()).isEqualTo(code));}
    protected long number(String sql,Object... args){return jdbc.queryForObject(sql,Long.class,args);}
    protected long reserved(){return number("SELECT COALESCE(SUM(reserved),0) FROM inventory");}
    @AfterEach void cleanup(){
        if(prior!=null)jdbc.update("UPDATE publication_control SET state=?,active_generation_id=?,switching_job_id=?,revision=? WHERE id=1",prior.get("state"),prior.get("active_generation_id"),prior.get("switching_job_id"),prior.get("revision"));
        for(long a:accountIds){
            jdbc.update("DELETE FROM checkout_quotes WHERE account_id=?",a);
            jdbc.update("DELETE m FROM stock_movements m JOIN orders o ON o.id=m.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE e FROM payment_events e JOIN payment_attempts p ON p.id=e.attempt_id JOIN orders o ON o.id=p.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE j FROM payment_query_jobs j JOIN payment_attempts p ON p.id=j.attempt_id JOIN orders o ON o.id=p.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE p FROM payment_attempts p JOIN orders o ON o.id=p.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE i FROM reservation_items i JOIN stock_reservations s ON s.id=i.reservation_id JOIN orders o ON o.id=s.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE s FROM stock_reservations s JOIN orders o ON o.id=s.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE i FROM order_items i JOIN orders o ON o.id=i.order_id WHERE o.account_id=?",a);
            jdbc.update("DELETE FROM orders WHERE account_id=?",a);jdbc.update("DELETE FROM client_operations WHERE owner_scope=?","MEMBER:"+a);
            jdbc.update("DELETE ci FROM cart_items ci JOIN carts c ON c.id=ci.cart_id WHERE c.account_id=?",a);jdbc.update("DELETE FROM carts WHERE account_id=?",a);
        }
        jdbc.update("DELETE FROM catalog_sync_jobs WHERE generation_id=?",generation);jdbc.update("DELETE FROM generation_products WHERE generation_id=?",generation);jdbc.update("DELETE FROM generation_categories WHERE generation_id=?",generation);jdbc.update("DELETE FROM catalog_generations WHERE id=?",generation);
        for(long p:productIds){jdbc.update("UPDATE products SET desired_revision_id=NULL WHERE id=?",p);jdbc.update("DELETE FROM inventory WHERE product_id=?",p);jdbc.update("DELETE FROM product_revisions WHERE product_id=?",p);jdbc.update("DELETE FROM products WHERE id=?",p);}
        for(long fx:fxIds)jdbc.update("DELETE FROM fx_snapshots WHERE id=?",fx);if(category!=0)jdbc.update("DELETE FROM categories WHERE id=?",category);for(long a:accountIds)jdbc.update("DELETE FROM accounts WHERE id=?",a);
    }
}
