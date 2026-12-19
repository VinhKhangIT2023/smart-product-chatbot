package thesis.webplatform.chat;

import java.nio.file.*;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Owned staging shutdown only. No network/admin endpoint or demo-profile lifecycle. */
@Component @Profile("aiu-staging")
public class Aiu05StagingLifecycle {
    private final ConfigurableApplicationContext context;private final Path stopFile;private final AtomicBoolean stopping=new AtomicBoolean();private Thread watcher;
    public Aiu05StagingLifecycle(ConfigurableApplicationContext context,@Value("${thesis.aiu05.stop-file:}") String path){
        this.context=context;
        if(path.isEmpty()){stopFile=null;return;}
        stopFile=Path.of(path).toAbsolutePath().normalize();
        Path allowed05=Path.of("tmp","aiu05","runs").toAbsolutePath().normalize();
        Path allowed06=Path.of("tmp","aiu06","runs").toAbsolutePath().normalize();
        if(!(stopFile.startsWith(allowed05)||stopFile.startsWith(allowed06))||!stopFile.getFileName().toString().equals("stop.request")||Files.exists(stopFile))throw new IllegalArgumentException("AIU05_STOP_PATH_INVALID");
    }
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void ready(){if(stopFile==null||watcher!=null)return;
        watcher=new Thread(()->{try{while(!stopping.get()){if(Files.isRegularFile(stopFile)){context.close();return;}Thread.sleep(250);}}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}},"aiu05-owned-stop");watcher.setDaemon(true);watcher.start();
    }
    @PreDestroy public void stop(){stopping.set(true);if(watcher!=null&&watcher!=Thread.currentThread()){watcher.interrupt();try{watcher.join(2000);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}}}
}
