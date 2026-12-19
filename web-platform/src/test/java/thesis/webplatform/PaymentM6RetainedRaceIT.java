package thesis.webplatform;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.payment.*;
import static org.assertj.core.api.Assertions.*;

/** Explicitly approved, retained synthetic engine fixtures. No provider HTTP,
 * publication pointer changes, old-row updates, deletes, DDL or cleanup. */
@SpringBootTest @ActiveProfiles("db-test") @TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="THESIS_M6_RETAINED_RACE_APPROVED",matches="true")
class PaymentM6RetainedRaceIT {
    @Autowired JdbcTemplate jdbc; @Autowired PlatformTransactionManager transactions; @Autowired ObjectMapper json;
    final Instant base=Instant.parse("2026-10-16T12:00:00Z");
    final List<Map<String,Object>> evidence=new ArrayList<>();
    final List<Long> products=new ArrayList<>();
    Map<String,Object> publication; long owner,category,generation; String run=UUID.randomUUID().toString();
    record Order(String id,long internal,long attempt,long job,long reservation,List<Long> products){}
    long n(String sql,Object... args){return jdbc.queryForObject(sql,Long.class,args);}
    <T>T tx(Supplier<T> action){return new TransactionTemplate(transactions).execute(s->action.get());}
    PaymentTransitions engine(long seconds){return new PaymentTransitions(jdbc,Clock.fixed(base.plusSeconds(seconds),ZoneOffset.UTC));}
    PaymentQueryJobs jobs(long seconds){return new PaymentQueryJobs(jdbc,Clock.fixed(base.plusSeconds(seconds),ZoneOffset.UTC),engine(seconds));}
    @BeforeAll void setup() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()",String.class)).isEqualTo("thesis_web_test");
        assertThat(jdbc.queryForObject("SELECT @@server_uuid",String.class)).isEqualTo("c274c987-6628-11f1-986f-005056c00001");
        var approval=json.readTree(Files.readString(Path.of("docs/verification/evidence/2026-10-16-M6/race-approval01.json")));
        assertThat(approval.path("approved").asBoolean()).isTrue();
        // One approved retained batch only. Even a failed execution requires review, never blind rerun.
        Files.writeString(Path.of("docs/verification/evidence/2026-10-16-M6/race-once.json"),"{\"run_id\":\""+run+"\"}",StandardOpenOption.CREATE_NEW);
        publication=jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1");
        tx(()->{
            String account=UUID.randomUUID().toString(),email=account+"@example.invalid";
            jdbc.update("INSERT INTO accounts(public_id,email_login,email_delivery,display_name,password_hash,role,email_verified_at,locked,must_change_password,security_revision,row_version,created_at,updated_at) VALUES(?,?,?,'M6 retained race fixture','not-for-login','MEMBER',UTC_TIMESTAMP(6),FALSE,FALSE,0,0,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",account,email,email);
            owner=n("SELECT id FROM accounts WHERE public_id=?",account);
            String cat=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO categories(public_id,name,normalized_path,path_hash,state,source,created_by,created_at,updated_at) VALUES(?,'M6 retained race fixture',?,?, 'ACTIVE','ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",cat,cat,cat.replace("-","")+"b".repeat(32),owner);
            category=n("SELECT id FROM categories WHERE public_id=?",cat);
            String gen=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO catalog_generations(public_id,state,manifest_hash,proof_json,product_count,schema_version,created_at) VALUES(?,'ACTIVE',?,JSON_OBJECT('fixture_only',TRUE),12,'M6_RACE_ONLY',UTC_TIMESTAMP(6))",gen,"b".repeat(64));
            generation=n("SELECT id FROM catalog_generations WHERE public_id=?",gen);
            jdbc.update("INSERT INTO generation_categories(generation_id,category_id) VALUES(?,?)",generation,category);
            evidence.add(Map.of("fixture","not published; engine only","run_id",run,"account_id",owner,"generation_id",generation,"category_id",category));return null;
        });
    }
    List<Long> stock(){return tx(()->{
        var ids=new ArrayList<Long>();
        for(int i=0;i<2;i++){
            String publicId=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO products(product_id,source,created_by,created_at,updated_at) VALUES(?,'ADMIN',?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",publicId,owner);
            long p=n("SELECT id FROM products WHERE product_id=?",publicId);ids.add(p);products.add(p);
            jdbc.update("INSERT INTO product_revisions(product_id,revision_no,category_id,title,attributes,pricing_mode,fixed_price_vnd,actor_id,created_at) VALUES(?,1,?,'M6 synthetic engine fixture',JSON_OBJECT(),'FIXED_VND',25000,?,UTC_TIMESTAMP(6))",p,category,owner);
            long r=n("SELECT id FROM product_revisions WHERE product_id=?",p);
            jdbc.update("UPDATE products SET desired_revision_id=? WHERE id=?",r,p);
            jdbc.update("INSERT INTO inventory(product_id,on_hand,reserved) VALUES(?,2,0)",p);
            jdbc.update("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,sellable) VALUES(?,?,?,25000,TRUE)",generation,p,r);
        }return ids;
    });}
    Order order(List<Long> ids){return tx(()->{
        String id=UUID.randomUUID().toString(),key=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) VALUES(?,'CHECKOUT',?,?,?,JSON_OBJECT('fixture_only',TRUE),'DONE',?)","MEMBER:"+owner,key,"b".repeat(64),id,LocalDateTime.ofInstant(base,ZoneOffset.UTC));
        long op=n("SELECT id FROM client_operations WHERE operation_key=?",key);
        jdbc.update("INSERT INTO orders(public_id,account_id,generation_id,checkout_operation_id,recipient_name,recipient_phone,recipient_address,total_vnd,created_at,expires_at,updated_at) VALUES(?,?,?,?,'Synthetic M6','0000000000','Synthetic fixture, no delivery',50000,?,?,?)",id,owner,generation,op,LocalDateTime.ofInstant(base,ZoneOffset.UTC),LocalDateTime.ofInstant(base.plusSeconds(900),ZoneOffset.UTC),LocalDateTime.ofInstant(base,ZoneOffset.UTC));
        long o=n("SELECT id FROM orders WHERE public_id=?",id);
        jdbc.update("INSERT INTO stock_reservations(order_id,held_at,expires_at) SELECT id,created_at,expires_at FROM orders WHERE id=?",o);
        long res=n("SELECT id FROM stock_reservations WHERE order_id=?",o);
        for(long p:ids){
            jdbc.update("INSERT INTO order_items(order_id,product_id,revision_id,product_public_id,title,attributes,quantity,unit_price_vnd,line_total_vnd,pricing_mode) SELECT ?,p.id,r.id,p.product_id,r.title,r.attributes,1,25000,25000,'FIXED_VND' FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id WHERE p.id=?",o,p);
            jdbc.update("INSERT INTO reservation_items(reservation_id,product_id,quantity) VALUES(?,?,1)",res,p);
            assertThat(jdbc.update("UPDATE inventory SET reserved=reserved+1,stock_version=stock_version+1 WHERE product_id=? AND on_hand-reserved>=1",p)).isEqualTo(1);
            jdbc.update("INSERT INTO stock_movements(product_id,kind,delta_on_hand,delta_reserved,event_key,occurred_at,order_id,reservation_id) VALUES(?,'HOLD',0,1,?,UTC_TIMESTAMP(6),?,?)",p,"HOLD:"+o+":"+p,o,res);
        }
        jdbc.update("INSERT INTO payment_attempts(order_id,txn_ref,amount_vnd,provider_create_time,expires_at) SELECT id,REPLACE(public_id,'-',''),50000,'20261016190000',expires_at FROM orders WHERE id=?",o);
        long a=n("SELECT id FROM payment_attempts WHERE order_id=?",o);
        jdbc.update("INSERT INTO payment_query_jobs(attempt_id,next_at,deadline,created_at,updated_at) VALUES(?,?,?,?,?)",a,LocalDateTime.ofInstant(base.plusSeconds(300),ZoneOffset.UTC),LocalDateTime.ofInstant(base.plusSeconds(86400),ZoneOffset.UTC),LocalDateTime.ofInstant(base,ZoneOffset.UTC),LocalDateTime.ofInstant(base,ZoneOffset.UTC));
        var result=new Order(id,o,a,n("SELECT id FROM payment_query_jobs WHERE attempt_id=?",a),res,List.copyOf(ids));
        evidence.add(Map.of("order_id",id,"attempt_id",a,"job_id",result.job(),"products",ids));return result;
    });}
    VnpayProtocol.Notification paid(Order o){return new VnpayProtocol.Notification(o.id().replace("-",""),"5000000","00","00","123456789",base.plusSeconds(299));}
    void race(String name,Supplier<?> first,Supplier<?> second) throws Exception {
        var barrier=new CyclicBarrier(2);var connections=ConcurrentHashMap.<Long>newKeySet();var pool=Executors.newFixedThreadPool(2);
        try{
            var futures=new ArrayList<Future<?>>();
            for(var action:List.of(first,second))futures.add(pool.submit(()->tx(()->{
                connections.add(n("SELECT CONNECTION_ID()"));
                try{barrier.await(10,TimeUnit.SECONDS);}catch(Exception e){throw new IllegalStateException("M6_RACE_BARRIER",e);}return action.get();
            })));
            for(var future:futures)future.get(25,TimeUnit.SECONDS);
            assertThat(connections).hasSize(2);evidence.add(Map.of("race",name,"connections",connections,"result","PASS"));
        }finally{pool.shutdownNow();}
    }
    void ready(Order o,String fulfillment){
        assertThat(jdbc.queryForMap("SELECT payment_state,fulfillment_state FROM orders WHERE id=?",o.internal())).containsEntry("payment_state","SUCCEEDED").containsEntry("fulfillment_state",fulfillment);
        assertThat(n("SELECT SUM(reserved) FROM inventory WHERE product_id IN (?,?)",o.products().get(0),o.products().get(1))).isZero();
    }
    @Test void cancelAndSuccessUseTwoConnections() throws Exception {
        var o=order(stock());race("cancel-success",()->engine(299).cancel(owner,o.id()),()->engine(299).applyVerified(paid(o),PaymentTransitions.Source.IPN));ready(o,"READY");
        assertThat(n("SELECT SUM(delta_on_hand) FROM stock_movements WHERE order_id=?",o.internal())).isEqualTo(-2);
    }
    @Test void exactExpiryAndSuccessUseTwoConnections() throws Exception {
        var o=order(stock());race("expiry-success",()->engine(900).readAndExpire(owner,o.id()),()->engine(900).applyVerified(paid(o),PaymentTransitions.Source.IPN));ready(o,"READY");
        assertThat(n("SELECT COUNT(*) FROM stock_movements WHERE order_id=? AND kind='RELEASE'",o.internal())).isEqualTo(2);
        assertThat(n("SELECT COUNT(*) FROM stock_movements WHERE order_id=? AND kind='LATE_CONSUME'",o.internal())).isEqualTo(2);
    }
    @Test void ipnAndClaimedQueryNeverConsumeTwice() throws Exception {
        var o=order(stock());var claim=tx(()->jobs(300).claimSelected(o.id(),0).orElseThrow());
        race("IPN-query-finish",()->engine(301).applyVerified(paid(o),PaymentTransitions.Source.IPN),()->jobs(301).finish(claim,new VnpayQueryResponseParser.Result("00",paid(o)),null));ready(o,"READY");
        assertThat(n("SELECT COUNT(*) FROM stock_movements WHERE order_id=? AND kind='CONSUME'",o.internal())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT state FROM payment_query_jobs WHERE id=?",String.class,o.job())).isEqualTo("DONE");
        assertThat(tx(()->engine(302).applyVerified(paid(o),PaymentTransitions.Source.IPN))).isEqualTo(PaymentTransitions.Ack.DUPLICATE);
        var failure=new VnpayProtocol.Notification(o.id().replace("-",""),"5000000","24","02","123456789",null);
        assertThat(tx(()->engine(901).applyVerified(failure,PaymentTransitions.Source.IPN))).isEqualTo(PaymentTransitions.Ack.DUPLICATE);ready(o,"READY");
    }
    @Test void twoLateOrdersRaceForLastUnitWithoutPartialConsume() throws Exception {
        var ids=stock();var a=order(ids);var b=order(ids);
        tx(()->{engine(299).cancel(owner,a.id());engine(299).cancel(owner,b.id());jdbc.update("UPDATE inventory SET on_hand=1 WHERE product_id=?",ids.get(1));return null;});
        race("late-last-unit",()->engine(300).applyVerified(paid(a),PaymentTransitions.Source.IPN),()->engine(300).applyVerified(paid(b),PaymentTransitions.Source.IPN));
        assertThat(n("SELECT COUNT(*) FROM orders WHERE id IN (?,?) AND fulfillment_state='READY'",a.internal(),b.internal())).isEqualTo(1);
        assertThat(n("SELECT COUNT(*) FROM orders WHERE id IN (?,?) AND fulfillment_state='PAYMENT_EXCEPTION'",a.internal(),b.internal())).isEqualTo(1);
        assertThat(n("SELECT SUM(delta_on_hand) FROM stock_movements WHERE order_id IN (?,?)",a.internal(),b.internal())).isEqualTo(-2);
        assertThat(n("SELECT SUM(on_hand) FROM inventory WHERE product_id IN (?,?)",ids.get(0),ids.get(1))).isEqualTo(1);
    }
    @Test void outerRollbackLeavesPendingAndThenRecovers(){
        var o=order(stock());var before=jdbc.queryForList("SELECT * FROM inventory WHERE product_id IN (?,?)",o.products().get(0),o.products().get(1));
        assertThatThrownBy(()->tx(()->{engine(299).applyVerified(paid(o),PaymentTransitions.Source.IPN);throw new IllegalStateException("M6_EXPECTED_OUTER_ROLLBACK");})).hasMessage("M6_EXPECTED_OUTER_ROLLBACK");
        assertThat(jdbc.queryForObject("SELECT payment_state FROM orders WHERE id=?",String.class,o.internal())).isEqualTo("PENDING");
        assertThat(jdbc.queryForList("SELECT * FROM inventory WHERE product_id IN (?,?)",o.products().get(0),o.products().get(1))).isEqualTo(before);
        assertThat(n("SELECT COUNT(*) FROM payment_events WHERE attempt_id=?",o.attempt())).isZero();
        tx(()->engine(299).applyVerified(paid(o),PaymentTransitions.Source.IPN));ready(o,"READY");
    }
    @Test void expiredLeaseCannotCommitAcrossConnectionAndNewClaim(){
        var o=order(stock());var stale=tx(()->jobs(300).claimSelected(o.id(),0).orElseThrow());
        var current=tx(()->jobs(390).claimSelected(o.id(),1).orElseThrow());
        assertThat(tx(()->jobs(391).finish(stale,new VnpayQueryResponseParser.Result("00",paid(o)),null))).isFalse();
        assertThat(tx(()->jobs(391).finish(current,new VnpayQueryResponseParser.Result("00",paid(o)),null))).isTrue();ready(o,"READY");
    }
    @AfterAll void retainedEvidence() throws Exception {
        assertThat(jdbc.queryForMap("SELECT * FROM publication_control WHERE id=1")).isEqualTo(publication);
        if(!products.isEmpty())assertThat(n("SELECT COALESCE(SUM(i.reserved),0) FROM inventory i JOIN products p ON p.id=i.product_id WHERE p.created_by=?",owner)).isZero();
        evidence.add(Map.of("publication_unchanged",true,"products",products,"mode","retained synthetic SQL; no provider; fixed fixture clock; no cleanup"));
        Files.writeString(Path.of("docs/verification/evidence/2026-10-16-M6/race-"+run+".json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(evidence),StandardOpenOption.CREATE_NEW);
    }
}
