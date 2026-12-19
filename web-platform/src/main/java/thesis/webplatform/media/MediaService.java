package thesis.webplatform.media;

import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import thesis.webplatform.account.AccountPrincipal;

@Service
@ConditionalOnProperty(name="thesis.media.enabled",havingValue="true")
public class MediaService {
    private final MediaMetadataService metadata;
    private final SafeImageDecoder decoder;
    private final MediaStorage storage;
    public MediaService(MediaMetadataService metadata,SafeImageDecoder decoder,MediaStorage storage){this.metadata=metadata;this.decoder=decoder;this.storage=storage;}
    public MediaMetadataService.Uploaded upload(AccountPrincipal actor,MultipartFile file){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Image IO must run outside database transaction.");
        metadata.authorize(actor);if(file==null||file.getSize()==0)throw new MediaException(422,"MEDIA_INVALID_IMAGE");if(file.getSize()>SafeImageDecoder.MAX_BYTES)throw new MediaException(413,"MEDIA_TOO_LARGE");
        try(var input=file.getInputStream()){
            var clean=decoder.clean(input,file.getContentType());var stored=storage.store(UUID.randomUUID().toString(),clean);return metadata.save(actor,stored);
        }catch(IOException e){throw new MediaException(503,"MEDIA_UPLOAD_UNAVAILABLE");}
    }
    public record Content(String type,byte[] bytes){}
    public MediaMetadataService.Asset checkAttachment(String id,AccountPrincipal actor){
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Image integrity IO must run outside database transaction.");
        var asset=metadata.lookup(id,actor,true);storage.read(asset.key(),asset.size(),asset.hash());return asset;
    }
    public Content content(String id,AccountPrincipal actor,boolean preview){var asset=metadata.lookup(id,actor,preview);return new Content(asset.type(),storage.read(asset.key(),asset.size(),asset.hash()));}
}
