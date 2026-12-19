package thesis.webplatform.account;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="thesis.admin.bootstrap-enabled",havingValue="true")
public class AdminBootstrapRunner implements ApplicationRunner {
    private final AdminBootstrapService service;
    private final ConfigurableApplicationContext context;
    @Value("${THESIS_BOOTSTRAP_EMAIL:}") private String email;
    @Value("${THESIS_BOOTSTRAP_NAME:}") private String name;
    @Value("${THESIS_BOOTSTRAP_PASSWORD:}") private String password;
    public AdminBootstrapRunner(AdminBootstrapService service,ConfigurableApplicationContext context) { this.service=service;this.context=context; }
    @Override public void run(ApplicationArguments args) {
        try {
            service.bootstrap(email,name,password);
            System.out.println("BOOTSTRAP_COMPLETE: ADMIN unverified, must-change; mail request QUEUED, no SMTP in this tool.");
        } catch (BootstrapRefusedException e) {
            throw e;
        } catch (AccountInputException e) {
            throw new IllegalStateException("BOOTSTRAP_INPUT_INVALID: review local email/name/password bounds; no account created.");
        } catch (org.springframework.dao.DataAccessException e) {
            throw new IllegalStateException("BOOTSTRAP_DATABASE_FAILURE: inspect safe metadata before retry; no secret diagnostics.");
        } finally { email=null;name=null;password=null;context.close(); }
    }
}
