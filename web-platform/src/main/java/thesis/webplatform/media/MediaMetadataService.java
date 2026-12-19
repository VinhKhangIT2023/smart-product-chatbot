package thesis.webplatform.media;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import thesis.webplatform.account.*;

@Service
public class MediaMetadataService {
    public record Asset(String assetId,String key,String type,int size,String hash){}
    public record Uploaded(String asset_id,String url,String content_type,int size){}
    public record Choice(String asset_id,String content_type,int size,String state,String preview_url){}
    public record Page(List<Choice> items,long total,int page,int size){}
    private final AccountRepository accounts;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public MediaMetadataService(AccountRepository accounts,JdbcTemplate jdbc,Clock clock){this.accounts=accounts;this.jdbc=jdbc;this.clock=clock;}
    private Account actor(AccountPrincipal principal,boolean lock){
        if(principal==null)throw new MediaException(401,"AUTHENTICATION_REQUIRED");
        var account=(lock?accounts.findForUpdate(principal.id()):accounts.findById(principal.id())).orElseThrow(()->new MediaException(401,"SESSION_EXPIRED"));
        if(!principal.isCurrent(account))throw new MediaException(401,"SESSION_EXPIRED");if(account.getRole()!=Account.Role.ADMIN||account.isMustChangePassword())throw new MediaException(403,"ACCESS_DENIED");return account;
    }
    @Transactional(readOnly=true) public void authorize(AccountPrincipal principal){actor(principal,false);}
    @Transactional(readOnly=true) public Page list(AccountPrincipal principal,int page,int size){
        actor(principal,false);if(page<0||size<1||size>100)throw new MediaException(422,"MEDIA_INVALID_FILTER");
        long total=jdbc.queryForObject("SELECT COUNT(*) FROM media_assets WHERE state IN ('STAGED','AVAILABLE')",Long.class);
        var rows=jdbc.query("SELECT public_id,content_type,byte_size,state FROM media_assets WHERE state IN ('STAGED','AVAILABLE') ORDER BY id DESC LIMIT ? OFFSET ?",(r,n)->new Choice(r.getString(1),r.getString(2),r.getInt(3),r.getString(4),"/api/admin/media/"+r.getString(1)),size,(long)page*size);
        return new Page(rows,total,page,size);
    }
    @Transactional public Uploaded save(AccountPrincipal principal,MediaStorage.Stored stored){
        var actor=actor(principal,true);jdbc.update("INSERT INTO media_assets(public_id,storage_key,content_type,byte_size,sha256,state,uploaded_by,created_at) VALUES(?,?,?,?,?,'STAGED',?,?)",stored.assetId(),stored.key(),stored.contentType(),stored.size(),stored.sha256(),actor.getId(),LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
        return new Uploaded(stored.assetId(),"/media/"+stored.assetId(),stored.contentType(),stored.size());
    }
    @Transactional(readOnly=true) public Asset lookup(String assetId,AccountPrincipal principal,boolean preview){
        if(preview)actor(principal,false);
        if(assetId==null||!assetId.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))throw new MediaException(404,"MEDIA_NOT_FOUND");
        String where=preview?" AND ma.state IN ('STAGED','AVAILABLE')":" AND ma.state='AVAILABLE' AND EXISTS (SELECT 1 FROM product_media pm JOIN generation_products gp ON gp.revision_id=pm.revision_id JOIN publication_control pc ON pc.active_generation_id=gp.generation_id JOIN catalog_generations g ON g.id=pc.active_generation_id JOIN products p ON p.id=gp.product_id JOIN product_revisions pr ON pr.id=gp.revision_id JOIN categories c ON c.id=pr.category_id WHERE pc.id=1 AND g.state='ACTIVE' AND g.manifest_hash IS NOT NULL AND g.proof_json IS NOT NULL AND p.immediate_disabled=FALSE AND c.state='ACTIVE' AND c.archived_at IS NULL AND pm.asset_id=ma.id)";
        var result=jdbc.query("SELECT ma.public_id,ma.storage_key,ma.content_type,ma.byte_size,ma.sha256 FROM media_assets ma WHERE ma.public_id=?"+where,(r,n)->new Asset(r.getString(1),r.getString(2),r.getString(3),Math.toIntExact(r.getLong(4)),r.getString(5)),assetId);
        if(result.size()!=1)throw new MediaException(404,"MEDIA_NOT_FOUND");return result.get(0);
    }
}
