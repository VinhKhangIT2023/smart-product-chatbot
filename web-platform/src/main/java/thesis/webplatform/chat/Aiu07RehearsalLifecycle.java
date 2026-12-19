package thesis.webplatform.chat;

import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Drain receipt and graceful owned stop on the explicitly selected AIU07 target. */
@Component @Profile({"aiu07-rehearsal","aiu07-demo"})
public class Aiu07RehearsalLifecycle {
    private final JdbcTemplate jdbc;private final ObjectMapper json;private final ConfigurableApplicationContext context;
    private final Path root;private final AtomicBoolean closing=new AtomicBoolean();private Thread watcher;
    @Value("${thesis.aiu07.expected-database:thesis_web_aiu07_rehearsal}") private String database;
    public Aiu07RehearsalLifecycle(JdbcTemplate jdbc,ObjectMapper json,ConfigurableApplicationContext context,
            @Value("${thesis.aiu07.runtime-directory:}") String directory){
        this.jdbc=jdbc;this.json=json;this.context=context;
        if(directory.isEmpty()){root=null;return;}
        root=Path.of(directory).toAbsolutePath().normalize();
        Path allowed=Path.of("tmp/aiu07/web").toAbsolutePath().normalize();
        if(!root.getParent().equals(allowed)||Files.exists(root.resolve("stop.request")))throw new IllegalArgumentException("AIU07_WEB_RUNTIME_ROOT");
    }
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void ready(){
        if(root==null||watcher!=null)return;
        if(!database.equals(jdbc.queryForObject("SELECT DATABASE()",String.class)))throw new IllegalStateException("AIU07_WEB_DATABASE_TARGET");
        watcher=new Thread(()->{
            try{
                while(!closing.get()){
                    boolean drain=Files.exists(root.resolve("drain.request"));
                    long active=drain?jdbc.queryForObject("SELECT COUNT(*) FROM chat_turns WHERE status='PROCESSING'",Long.class):-1;
                    if(drain&&active==0&&!Files.exists(root.resolve("quiet.json"))){
                        try(var out=Files.newOutputStream(root.resolve("quiet.json"),StandardOpenOption.CREATE_NEW)){
                            out.write(json.writeValueAsBytes(Map.of("pid",ProcessHandle.current().pid(),"processing",0)));
                        }
                    }
                    if(drain&&active==0&&Files.exists(root.resolve("stop.request"))){context.close();return;}
                    Thread.sleep(250);
                }
            }catch(InterruptedException e){Thread.currentThread().interrupt();}
            catch(Exception e){
                // Keep the process/receipts for operator inspection; no forced shutdown of a live turn.
                try{Files.writeString(root.resolve("lifecycle-failure.json"),"{\"code\":\"AIU07_DRAIN_INSPECTION_REQUIRED\"}",StandardOpenOption.CREATE_NEW);}
                catch(Exception receiptFailure){org.slf4j.LoggerFactory.getLogger(Aiu07RehearsalLifecycle.class).error("AIU07_DRAIN_FAILURE_RECEIPT_UNAVAILABLE");}
            }
        },"aiu07-owned-web-drain");watcher.setDaemon(true);watcher.start();
    }
    @PreDestroy public void close(){closing.set(true);if(watcher!=null&&watcher!=Thread.currentThread())watcher.interrupt();}
}
