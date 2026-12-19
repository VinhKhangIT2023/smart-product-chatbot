package thesis.webplatform.media;

import java.io.*;
import java.nio.file.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import thesis.webplatform.catalog.CatalogSourceReader;

@Component
@ConditionalOnProperty(name="thesis.media.enabled",havingValue="true")
public final class MediaStorage {
    public record Stored(String assetId,String key,String contentType,int size,String sha256){}
    private final Path root,staging,objects;
    public MediaStorage(@Value("${thesis.media.root}") String directory){
        try{
            if(directory==null||directory.isBlank())throw new IOException();Path candidate=Path.of(directory).toAbsolutePath().normalize();Path cwd=Path.of(".").toRealPath();
            if(candidate.startsWith(cwd)||candidate.startsWith(cwd.resolveSibling("ai-service"))||candidate.startsWith(cwd.resolveSibling("thesis-hub")))throw new IOException();
            Files.createDirectories(candidate);root=candidate.toRealPath();if(!root.equals(candidate)||Files.isSymbolicLink(candidate))throw new IOException();
            staging=directory(root.resolve("staging"));objects=directory(root.resolve("objects"));
        }catch(IOException|IllegalArgumentException e){throw new MediaException(503,"MEDIA_STORAGE_UNAVAILABLE");}
    }
    private static Path directory(Path path) throws IOException {Files.createDirectories(path);if(Files.isSymbolicLink(path)||!path.toRealPath().equals(path))throw new IOException();return path;}
    private void guard() throws IOException {if(!root.toRealPath().equals(root)||!staging.toRealPath().equals(staging)||!objects.toRealPath().equals(objects))throw new IOException();}
    public Stored store(String assetId,SafeImageDecoder.CleanImage image){
        String key=key(assetId,image.extension());byte[] bytes=image.bytes();if(bytes.length==0||bytes.length>SafeImageDecoder.MAX_BYTES)throw new MediaException(413,"MEDIA_TOO_LARGE");
        try{
            guard();Path pending=staging.resolve(key),target=objects.resolve(key);
            // Copy refuses existing targets. No DB record exposes a partial file, and no file is ever replaced.
            try(var output=Files.newOutputStream(pending,StandardOpenOption.CREATE_NEW)){output.write(bytes);}
            Files.copy(pending,target);
            return new Stored(assetId,key,image.contentType(),bytes.length,CatalogSourceReader.sha256(bytes));
        }catch(FileAlreadyExistsException e){throw new MediaException(409,"MEDIA_STORAGE_COLLISION");}
        catch(IOException e){throw new MediaException(503,"MEDIA_STORAGE_UNAVAILABLE");}
    }
    public byte[] read(String key,int expectedSize,String expectedHash){
        if(key==null||!key.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(jpg|png)"))throw new MediaException(503,"MEDIA_STORAGE_INVALID");
        try{
            guard();Path file=objects.resolve(key);if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||!file.toRealPath().startsWith(objects))throw new IOException();
            byte[] bytes;try(var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){bytes=input.readNBytes(SafeImageDecoder.MAX_BYTES+1);}
            if(bytes.length!=expectedSize||bytes.length>SafeImageDecoder.MAX_BYTES||!CatalogSourceReader.sha256(bytes).equals(expectedHash))throw new MediaException(503,"MEDIA_INTEGRITY_FAILED");
            return bytes;
        }catch(MediaException e){throw e;}catch(IOException e){throw new MediaException(503,"MEDIA_STORAGE_UNAVAILABLE");}
    }
    private static String key(String id,String extension){
        if(id==null||!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")||!java.util.Set.of("jpg","png").contains(extension))throw new MediaException(422,"MEDIA_INVALID_ID");return id+"."+extension;
    }
}
