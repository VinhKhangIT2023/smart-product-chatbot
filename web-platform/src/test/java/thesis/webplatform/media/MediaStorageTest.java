package thesis.webplatform.media;

import java.nio.file.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import thesis.webplatform.catalog.CatalogSourceReader;
import static org.assertj.core.api.Assertions.*;

class MediaStorageTest {
    @TempDir Path root;
    @Test void uniqueKeysPreserveExistingFilesAndReadRequiresMatchingSizeAndHash() throws Exception {
        var storage=new MediaStorage(root.toString());byte[] png=SafeImageDecoderTest.image("png");var clean=new SafeImageDecoder.CleanImage(png,"image/png","png",16,12);String id=UUID.randomUUID().toString();var stored=storage.store(id,clean);
        assertThat(storage.read(stored.key(),stored.size(),stored.sha256())).isEqualTo(png);assertThatThrownBy(()->storage.store(id,clean)).hasMessage("MEDIA_STORAGE_COLLISION");assertThat(Files.readAllBytes(root.resolve("objects").resolve(stored.key()))).isEqualTo(png);
        assertThatThrownBy(()->storage.read("../private",1,"a".repeat(64))).hasMessage("MEDIA_STORAGE_INVALID");assertThatThrownBy(()->storage.read(stored.key(),stored.size()+1,stored.sha256())).hasMessage("MEDIA_INTEGRITY_FAILED");
        Files.write(root.resolve("objects").resolve(stored.key()),new byte[]{1,2,3});assertThatThrownBy(()->storage.read(stored.key(),stored.size(),stored.sha256())).hasMessage("MEDIA_INTEGRITY_FAILED");
    }
    @Test void missingFileBadIdAndSourceRootNeverBecomeServedPaths(){
        var storage=new MediaStorage(root.toString());assertThatThrownBy(()->storage.read(UUID.randomUUID()+".png",3,"a".repeat(64))).hasMessage("MEDIA_STORAGE_UNAVAILABLE");assertThatThrownBy(()->storage.store("../../other",new SafeImageDecoder.CleanImage(new byte[]{1},"image/png","png",1,1))).hasMessage("MEDIA_INVALID_ID");assertThatThrownBy(()->new MediaStorage(Path.of("src").toAbsolutePath().toString())).hasMessage("MEDIA_STORAGE_UNAVAILABLE");
    }
}
