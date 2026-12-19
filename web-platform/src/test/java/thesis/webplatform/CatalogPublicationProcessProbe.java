package thesis.webplatform;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.catalog.CatalogSourceReader;
import static org.assertj.core.api.Assertions.*;

/** Test-only packaged publication restart. Only synthetic service credentials. */
final class CatalogPublicationProcessProbe {
    static void run(ObjectMapper json,JdbcTemplate jdbc,String base,long generation,BooleanSupplier dispatched,Runnable allowReadback)throws Exception {
        Path root=Path.of("").toAbsolutePath(),jar=root.resolve("target/web-platform-0.0.1-SNAPSHOT.jar");
        String locations="classpath:db/migration,filesystem:"+root.resolve("src/test/resources/db/test-migration").toString().replace('\\','/');
        var proof=new LinkedHashMap<String,Object>();proof.put("mode","thesis_web_test / synthetic AI / no Qwen");proof.put("jar_sha256",CatalogSourceReader.sha256(Files.readAllBytes(jar)));var rounds=new ArrayList<Map<String,Object>>();
        for(int round=1;round<=2;round++){
            Path log=Files.createTempFile(root.resolve("tmp"),"w09-publication-process-"+round+"-",".txt");
            Process process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java.exe").toString(),"-jar",jar.toString(),"--server.port=0","--spring.profiles.active=db-test","--spring.flyway.locations="+locations,
                    "--thesis.catalog.sync-worker-enabled=true","--thesis.ai.base-url="+base,"--thesis.ai.auth-header-name=X-Test-Service","--thesis.ai.auth-header-value=synthetic-only",
                    "--thesis.chat.enabled=false","--thesis.chat.recovery-enabled=false","--thesis.mail.worker-enabled=false","--thesis.fx.worker-enabled=false","--thesis.payment.expiry-enabled=false").directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            var record=new LinkedHashMap<String,Object>();record.put("round",round);record.put("pid",process.pid());record.put("startup_log",root.relativize(log).toString());
            try{
                final int current=round;
                await(process,()->{
                    var p=jdbc.queryForMap("SELECT state,active_generation_id FROM publication_control WHERE id=1");
                    if(current==2)return "AVAILABLE".equals(p.get("state"))&&Objects.equals(p.get("active_generation_id"),generation);
                    var j=jdbc.queryForMap("SELECT state,error_code,lease_owner FROM catalog_sync_jobs WHERE generation_id=?",generation);
                    return dispatched.getAsBoolean()&&"SWITCHING".equals(p.get("state"))&&"SYNC_REMOTE_TEMPORARY".equals(j.get("error_code"))&&j.get("lease_owner")==null;
                });
                record.put("outcome",round==1?"ACK lost / durable SWITCHING":"readback proof / AVAILABLE");
            }finally{
                if(process.isAlive()){process.destroy();if(!process.waitFor(10,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(10,TimeUnit.SECONDS);}}
                assertThat(process.isAlive()).isFalse();record.put("owned_process_stopped",true);rounds.add(record);
            }
            if(round==1)allowReadback.run();
        }
        proof.put("rounds",rounds);proof.put("result","PASS");
        Path receipt=root.resolve("docs/verification/evidence/2026-10-11-W09/publication-restart-"+UUID.randomUUID()+".json");Files.writeString(receipt,json.writeValueAsString(proof),StandardOpenOption.CREATE_NEW);
        System.out.println("PUBLICATION_RESTART_RECEIPT "+root.relativize(receipt));
    }
    private static void await(Process process,BooleanSupplier condition)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(45);
        while(System.nanoTime()<deadline){if(!process.isAlive())throw new IllegalStateException("Synthetic publication process exited");if(condition.getAsBoolean())return;Thread.sleep(100);}
        throw new IllegalStateException("Synthetic publication checkpoint timed out");
    }
    private CatalogPublicationProcessProbe(){}
}
