package thesis.webplatform.catalog.sync;

import java.nio.file.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.config.MySqlTargetGuard;

@Component
@ConditionalOnProperty(name="thesis.catalog.operator-enabled",havingValue="true")
public class CatalogOperatorRunner implements ApplicationRunner {
    private final CatalogOperatorService operator;private final ConfigurableApplicationContext context;
    private final ObjectMapper json;private final DataSource source;private final Environment environment;
    @Value("${thesis.catalog.operator-action:status}") private String action;
    @Value("${thesis.catalog.operator-report}") private String reportPath;
    @Value("${thesis.catalog.operator-version:}") private String version;
    @Value("${thesis.catalog.operator-job:}") private String job;
    @Value("${thesis.catalog.operator-hash:}") private String hash;
    @Value("${thesis.catalog.operator-control-revision:-1}") private long controlRevision;
    @Value("${thesis.catalog.operator-job-revision:-1}") private long jobRevision;
    @Value("${thesis.catalog.operator-dev-enabled:false}") private boolean devEnabled;
    @Value("${thesis.catalog.operator-drain-seconds:1800}") private int drainSeconds;
    public CatalogOperatorRunner(CatalogOperatorService operator,ConfigurableApplicationContext context,ObjectMapper json,DataSource source,Environment environment){this.operator=operator;this.context=context;this.json=json;this.source=source;this.environment=environment;}
    private void target(boolean mutation)throws Exception{
        boolean test=environment.matchesProfiles("db-test");String database=test?"thesis_web_test":"thesis_web";
        try(var connection=source.getConnection()){
            MySqlTargetGuard.checkUrl(connection.getMetaData().getURL(),test);
            try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT DATABASE(),VERSION(),@@server_uuid,CURRENT_USER(),@@session.time_zone")){
                if(!row.next()||!database.equals(row.getString(1))||!"8.0.46".equals(row.getString(2))||!"c274c987-6628-11f1-986f-005056c00001".equals(row.getString(3))||!(database+"_app@localhost").equals(row.getString(4))||!Set.of("UTC","+00:00").contains(row.getString(5)))throw new CatalogSyncException("SYNC_OPERATOR_DATABASE_TARGET_INVALID");
            }
            try(var statement=connection.createStatement();var row=statement.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")){if(!row.next()||row.getString(2).isBlank())throw new CatalogSyncException("SYNC_OPERATOR_DATABASE_TLS_REQUIRED");}
            if(mutation){
                if(!test&&!devEnabled)throw new CatalogSyncException("SYNC_OPERATOR_M1_MUTATIONS_TEST_ONLY");
                try(var statement=connection.createStatement();var row=statement.executeQuery("SELECT version,checksum,success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1")){if(!row.next()||!"18".equals(row.getString(1))||row.getInt(2)!=-1194793796||!row.getBoolean(3))throw new CatalogSyncException("SYNC_OPERATOR_SCHEMA_REQUIRED");}
            }
        }
    }
    private CatalogOperatorTransactions.Identity identity(){
        CatalogFreezeService.uuid(version);CatalogFreezeService.uuid(job);
        if(!hash.matches("[a-f0-9]{64}")||controlRevision<0||jobRevision<0)throw new CatalogSyncException("SYNC_OPERATOR_IDENTITY_REQUIRED");
        return new CatalogOperatorTransactions.Identity(version,job,hash,controlRevision,jobRevision);
    }
    @Override public void run(ApplicationArguments args)throws Exception{
        try{
            Path root=Path.of(devEnabled?"tmp/catalog-m2/receipts":"tmp/catalog-operator/receipts").toAbsolutePath().normalize();Files.createDirectories(root);
            Path report=Path.of(reportPath).toAbsolutePath().normalize();
            if(!report.getParent().toRealPath().equals(root.toRealPath()))throw new CatalogSyncException("SYNC_OPERATOR_REPORT_UNSAFE");
            try(var output=Files.newOutputStream(report,StandardOpenOption.CREATE_NEW)){
                var result=new LinkedHashMap<String,Object>();result.put("action",action);result.put("time_utc",java.time.Instant.now().toString());
                try{
                    target(!Set.of("status","remote-status","m2-verify-published").contains(action));
                    switch(action){
                        case "status"->result.put("status",operator.status());
                        case "remote-status"->{result.put("status",operator.status());result.put("remote",operator.remoteStatus());}
                        case "step"->{operator.step();result.put("status",operator.status());}
                        case "retry-failed"->{operator.retryFailed(identity());result.put("status",operator.status());}
                        case "reconcile-error"->{operator.reconcileError(identity());result.put("status",operator.status());}
                        case "rollback"->{CatalogFreezeService.uuid(version);operator.rollback(version);result.put("status",operator.status());}
                        case "m2-freeze-head"->{requireM2();result.put("freeze",operator.freezeHead());result.put("status",operator.status());}
                        case "m2-drain"->{requireM2();result.put("drain",operator.drain(drainSeconds));result.put("status",operator.status());}
                        case "m2-refresh-fx"->{requireM2();result.put("fx",operator.refreshFx());result.put("status",operator.status());}
                        case "m2-verify-published"->{requireM2();result.put("verification",operator.verifyPublished());result.put("status",operator.status());}
                        default->throw new CatalogSyncException("SYNC_OPERATOR_ACTION_INVALID");
                    }
                    result.put("result","PASS");
                }catch(CatalogSyncException e){result.put("result","REFUSED");result.put("error_code",e.code());}
                catch(DataAccessException e){result.put("result","REFUSED");result.put("error_code","SYNC_DATABASE_FAILURE");}
                output.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(result));
            }
            System.out.println("CATALOG_OPERATOR_RECEIPT="+report);
        }finally{context.close();}
    }
    private void requireM2(){if(!devEnabled||environment.matchesProfiles("db-test"))throw new CatalogSyncException("SYNC_M2_EXPLICIT_DEV_TARGET_REQUIRED");}
}
