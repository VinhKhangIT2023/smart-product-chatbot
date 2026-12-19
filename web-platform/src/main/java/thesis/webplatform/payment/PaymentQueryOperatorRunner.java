package thesis.webplatform.payment;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.config.MySqlTargetGuard;

/** Local, explicit one-attempt querydr. Disabled in the website; no public route or queue scan. */
@Component
@ConditionalOnProperty(name="thesis.payment.query-operator-enabled",havingValue="true")
public class PaymentQueryOperatorRunner implements ApplicationRunner {
    private final PaymentQueryJobs jobs;
    private final VnpayQueryClient client;
    private final DataSource source;
    private final Environment environment;
    private final ObjectMapper json;
    private final ConfigurableApplicationContext context;
    @Value("${thesis.payment.query-operator-order:}") private String order;
    @Value("${thesis.payment.query-operator-revision:-1}") private long revision;
    @Value("${thesis.payment.query-operator-report:}") private String reportPath;

    public PaymentQueryOperatorRunner(PaymentQueryJobs jobs,VnpayQueryClient client,DataSource source,
            Environment environment,ObjectMapper json,ConfigurableApplicationContext context){
        this.jobs=jobs;this.client=client;this.source=source;this.environment=environment;this.json=json;this.context=context;
    }
    @Override public void run(ApplicationArguments args)throws Exception{
        try{
            Path root=Path.of("tmp/payment-m6/receipts").toAbsolutePath().normalize();
            Files.createDirectories(root);
            Path report=Path.of(reportPath).toAbsolutePath().normalize();
            if(!report.getParent().toRealPath().equals(root.toRealPath())||
                    !report.getFileName().toString().matches("[a-f0-9-]{36}\\.json"))throw new IllegalArgumentException("VNPAY_QUERY_REPORT_UNSAFE");
            // Reserve the receipt before any claim/HTTP. An existing receipt never repeats effects.
            try(var output=Files.newOutputStream(report,StandardOpenOption.CREATE_NEW)){
                var result=new LinkedHashMap<String,Object>();
                result.put("started_utc",Instant.now().toString());result.put("order_id",order);
                result.put("expected_revision",revision);result.put("http_attempted",false);
                try{
                    target();
                    var claim=jobs.claimSelected(order,revision);
                    if(claim.isEmpty()){
                        result.put("result","REFUSED");result.put("code","VNPAY_QUERY_NOT_DUE_OR_FENCED");
                    }else{
                        var selected=claim.get();
                        result.put("job_id",selected.job());result.put("attempt_id",selected.attempt());
                        result.put("claim_revision",selected.revision());result.put("request_id",selected.request().requestId());
                        result.put("http_attempted",true);
                        VnpayQueryResponseParser.Result response=null;String failure=null;
                        try{response=client.query(selected.request());}
                        catch(VnpayQueryException error){failure=error.getMessage();}
                        catch(RuntimeException error){failure="VNPAY_QUERY_WORKER_FAILURE";}
                        boolean committed=jobs.finish(selected,response,failure);
                        result.put("response_verified",response!=null);
                        result.put("response_code",response==null?"UNKNOWN":response.responseCode());
                        result.put("transaction_status",response==null||response.notification()==null?"UNKNOWN":response.notification().transactionStatus());
                        result.put("finish_committed",committed);
                        result.put("code",failure==null?"VNPAY_QUERY_RESPONSE_VALIDATED":failure);
                        result.put("result",committed&&response!=null?"PASS":"UNRESOLVED");
                    }
                }catch(RuntimeException error){
                    // Never print provider/SQL exceptions or URL/credentials. A claimed lease recovers normally.
                    result.put("result","REFUSED");result.put("code","VNPAY_QUERY_OPERATOR_REFUSED_OR_INTERRUPTED");
                }
                result.put("finished_utc",Instant.now().toString());
                output.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
            }
            System.out.println("PAYMENT_QUERY_OPERATOR_RECEIPT="+report);
        }finally{context.close();}
    }
    private void target(){
        if(environment.matchesProfiles("db-test")||!environment.getProperty("thesis.payment.enabled",Boolean.class,false)||
                environment.getProperty("thesis.payment.reconciliation-enabled",Boolean.class,false)||
                environment.getProperty("thesis.catalog.operator-enabled",Boolean.class,false))throw new IllegalStateException("VNPAY_QUERY_TARGET_INVALID");
        try(var connection=source.getConnection()){
            MySqlTargetGuard.checkUrl(connection.getMetaData().getURL(),false);
            try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT DATABASE(),VERSION(),@@server_uuid,CURRENT_USER(),@@session.time_zone")){
                if(!row.next()||!"thesis_web".equals(row.getString(1))||!"8.0.46".equals(row.getString(2))||
                        !"c274c987-6628-11f1-986f-005056c00001".equals(row.getString(3))||
                        !"thesis_web_app@localhost".equals(row.getString(4))||!Set.of("UTC","+00:00").contains(row.getString(5)))throw new IllegalStateException();
            }
            try(var statement=connection.createStatement();var row=statement.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")){
                if(!row.next()||row.getString(2).isBlank())throw new IllegalStateException();
            }
            try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT version,checksum,success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1")){
                if(!row.next()||!"18".equals(row.getString(1))||row.getInt(2)!=-1194793796||!row.getBoolean(3))throw new IllegalStateException();
            }
        }catch(Exception error){throw new IllegalStateException("VNPAY_QUERY_TARGET_INVALID");}
    }
}
