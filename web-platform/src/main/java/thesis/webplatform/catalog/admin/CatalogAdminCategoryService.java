package thesis.webplatform.catalog.admin;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.account.AccountPrincipal;
import thesis.webplatform.catalog.*;

@Service
public class CatalogAdminCategoryService {
    public record Input(String operationKey,String name,String parentId){
        public Input {
            uuid(operationKey);if(parentId!=null)uuid(parentId);
            name=name==null?"":name.strip();
            if(name.isEmpty()||name.codePointCount(0,name.length())>255||name.indexOf('>')>=0||name.codePoints().anyMatch(c->Character.isISOControl(c)||c>=0xd800&&c<=0xdfff))throw CatalogAdminReadService.invalid();
        }
    }
    public record Created(String category_id,String generation_id,String job_id,String state) {}
    private record Category(long id,Long parent,String path) {}
    private final JdbcTemplate jdbc;
    private final CatalogGenerationWriter generations;
    private final ObjectMapper json;
    private final Clock clock;
    public CatalogAdminCategoryService(JdbcTemplate jdbc,CatalogGenerationWriter generations,ObjectMapper json,Clock clock){this.jdbc=jdbc;this.generations=generations;this.json=json;this.clock=clock;}
    @Transactional
    public Created create(AccountPrincipal principal,Input input,String requestId){
        uuid(requestId);generations.lock();CatalogAdminAuthorization.require(jdbc,principal);
        var payload=new LinkedHashMap<String,Object>();payload.put("name",input.name());payload.put("parent_id",input.parentId());
        String hash=CatalogSourceReader.sha256(json.writeValueAsBytes(payload)),scope="ADMIN:"+principal.id();
        var operations=jdbc.queryForList("SELECT payload_hash,result_json FROM client_operations WHERE owner_scope=? AND kind='CREATE_CATEGORY' AND operation_key=? FOR UPDATE",scope,input.operationKey());
        if(!operations.isEmpty()){
            var operation=operations.get(0);if(!hash.equals(operation.get("payload_hash")))throw error(409,"OPERATION_KEY_CONFLICT","Mã thao tác đã dùng cho dữ liệu khác. Vui lòng tải lại form.");
            return json.readValue((String)operation.get("result_json"),Created.class);
        }
        generations.requireStable();
        if(jdbc.queryForObject("SELECT COUNT(*) FROM categories WHERE archived_at IS NULL",Long.class)>=10000)throw error(409,"CATALOG_TAXONOMY_LIMIT","Danh mục đã đạt giới hạn cấu hình.");
        Long parent=null;String path=input.name();
        if(input.parentId()!=null){
            var rows=jdbc.query("SELECT id,parent_id,normalized_path FROM categories WHERE public_id=? AND archived_at IS NULL FOR SHARE",(r,n)->new Category(r.getLong(1),(Long)r.getObject(2),r.getString(3)),input.parentId());
            if(rows.isEmpty())throw error(404,"CATEGORY_NOT_FOUND","Không tìm thấy danh mục cha.");
            var c=rows.get(0);parent=c.id();path=c.path()+" > "+input.name();
            var seen=new HashSet<Long>();
            while(c!=null){
                if(!seen.add(c.id()))throw error(409,"CATEGORY_CYCLE","Danh mục cha có vòng lặp; cần kiểm tra trước khi thêm.");
                if(c.parent()==null)break;
                var ancestors=jdbc.query("SELECT id,parent_id,normalized_path FROM categories WHERE id=? FOR SHARE",(r,n)->new Category(r.getLong(1),(Long)r.getObject(2),r.getString(3)),c.parent());
                if(ancestors.isEmpty())throw error(409,"CATEGORY_PARENT_INVALID","Quan hệ danh mục cha không hợp lệ.");c=ancestors.get(0);
            }
        }
        if(path.getBytes(StandardCharsets.UTF_8).length>8192)throw CatalogAdminReadService.invalid();
        String pathHash=CatalogSourceReader.sha256(path.getBytes(StandardCharsets.UTF_8));
        var duplicate=jdbc.queryForList("SELECT normalized_path,archived_at FROM categories WHERE path_hash=? FOR SHARE",pathHash);
        if(!duplicate.isEmpty()&&duplicate.get(0).get("archived_at")!=null&&path.equals(duplicate.get(0).get("normalized_path")))
            throw error(409,"CATEGORY_PATH_ARCHIVED","Đường dẫn thuộc danh mục đã lưu trữ. Vui lòng chọn tên hoặc danh mục cha khác.");
        if(!duplicate.isEmpty())throw error(409,path.equals(duplicate.get(0).get("normalized_path"))?"CATEGORY_PATH_CONFLICT":"CATEGORY_PATH_HASH_CONFLICT","Đường dẫn danh mục đã tồn tại hoặc cần kiểm tra trùng mã.");
        String category=UUID.randomUUID().toString();LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        jdbc.update("INSERT INTO categories(public_id,parent_id,name,normalized_path,path_hash,state,source,created_by,created_at,updated_at) VALUES(?,?,?,?,?,'PENDING','ADMIN',?,?,?)",category,parent,input.name(),path,pathHash,principal.id(),now,now);
        long id=jdbc.queryForObject("SELECT id FROM categories WHERE public_id=?",Long.class,category);
        var queued=generations.enqueue();var result=new Created(category,queued.generationId(),queued.jobId(),"PENDING");
        jdbc.update("INSERT INTO catalog_admin_audit(actor_id,target_category_id,action,after_safe,occurred_at,request_id) VALUES(?,?,'CREATE_CATEGORY',?,?,?)",principal.id(),id,json.writeValueAsString(Map.of("category_id",category,"row_version",0,"state","PENDING")),now,requestId);
        jdbc.update("INSERT INTO client_operations(owner_scope,kind,operation_key,payload_hash,result_reference,result_json,state,created_at) VALUES(?,'CREATE_CATEGORY',?,?,?,?, 'DONE',?)",scope,input.operationKey(),hash,category,json.writeValueAsString(result),now);
        return result;
    }
    private static void uuid(String value){try{if(value==null||!UUID.fromString(value).toString().equals(value))throw new IllegalArgumentException();}catch(IllegalArgumentException e){throw CatalogAdminReadService.invalid();}}
    private static CatalogRequestException error(int status,String code,String message){return new CatalogRequestException(status,code,message);}
}
