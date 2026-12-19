package thesis.webplatform.catalog.admin;

import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.CatalogRequestException;
import thesis.webplatform.media.*;

/** Image integrity is checked before opening the mutation transaction. */
@Service
public class CatalogAdminProductService {
    private final CatalogAdminReadService reads;
    private final CatalogAdminProductWrites writes;
    private final ObjectProvider<MediaService> media;
    public CatalogAdminProductService(CatalogAdminReadService reads,CatalogAdminProductWrites writes,ObjectProvider<MediaService> media){this.reads=reads;this.writes=writes;this.media=media;}
    public CatalogAdminProductWrites.Changed create(AccountPrincipal actor,JsonNode body,String requestId){var input=CatalogProductInput.create(body);var previous=writes.replay(actor,input);return previous.isPresent()?previous.get():writes.create(actor,input,check(actor,input.draft().media()),requestId);}
    public CatalogAdminProductWrites.Changed edit(AccountPrincipal actor,String product,JsonNode body,String requestId){
        CatalogProductInput.shape(body,false);var input=CatalogProductInput.edit(body,reads.detail(actor,product));return writes.edit(actor,product,input,check(actor,input.draft().media()),requestId);
    }
    public CatalogAdminProductWrites.Changed disable(AccountPrincipal actor,String product,JsonNode body,String requestId){
        if(body==null||!body.isObject()||body.size()!=1||!body.has("expected_revision"))throw CatalogAdminReadService.invalid();return writes.disable(actor,product,CatalogProductInput.number(body.get("expected_revision"),true),requestId);
    }
    private Map<String,MediaMetadataService.Asset> check(AccountPrincipal actor,List<CatalogProductInput.Media> images){
        var checked=new HashMap<String,MediaMetadataService.Asset>();
        for(var image:images)if(image.assetId()!=null&&!checked.containsKey(image.assetId())){
            var service=media.getIfAvailable();if(service==null)throw new CatalogRequestException(503,"MEDIA_SERVICE_UNAVAILABLE","Chưa cấu hình kho ảnh; vui lòng chọn URL HTTPS hoặc bổ sung cấu hình.");
            checked.put(image.assetId(),service.checkAttachment(image.assetId(),actor));
        }
        return Map.copyOf(checked);
    }
}
