package thesis.webplatform.chat;

import java.nio.file.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import static org.assertj.core.api.Assertions.*;

class Aiu05StagingLifecycleTest {
    @Test void acceptsOwnedStopNamesInBothStagingNamespaces(){
        try(var context=new GenericApplicationContext()){
            for(String namespace:new String[]{"aiu05","aiu06"}){
                String path=Path.of("tmp",namespace,"runs",UUID.randomUUID().toString(),"stop.request").toString();
                assertThatCode(()->new Aiu05StagingLifecycle(context,path)).doesNotThrowAnyException();
            }
        }
    }
    @Test void rejectsTraversalOtherNamespacesAndUnexpectedFilenames(){
        try(var context=new GenericApplicationContext()){
            for(String path:new String[]{"tmp/other/runs/stop.request","tmp/aiu06/runs/../escape/stop.request","tmp/aiu06/runs/run/other.txt"}){
                assertThatThrownBy(()->new Aiu05StagingLifecycle(context,path)).isInstanceOf(IllegalArgumentException.class);
            }
        }
    }
    @Test void rejectsAnExistingStopFileBeforeStartingWatcher()throws Exception{
        Path root=Path.of("tmp","aiu06","runs").toAbsolutePath().normalize();Files.createDirectories(root);
        Path owned=Files.createTempDirectory(root,"lifecycle-test-");Path stop=owned.resolve("stop.request");
        try(var context=new GenericApplicationContext()){
            Files.createFile(stop);
            assertThatThrownBy(()->new Aiu05StagingLifecycle(context,stop.toString())).isInstanceOf(IllegalArgumentException.class);
        }finally{Files.deleteIfExists(stop);Files.delete(owned);}
    }
}
