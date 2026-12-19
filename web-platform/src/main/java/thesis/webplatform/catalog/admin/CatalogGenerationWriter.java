package thesis.webplatform.catalog.admin;

import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import thesis.webplatform.catalog.CatalogRequestException;
import thesis.webplatform.pricing.*;

/** Snapshot desired content and taxonomy; queue only, never publish or call a provider. */
@Service
@Transactional(propagation=Propagation.MANDATORY)
public class CatalogGenerationWriter {
    public record Queued(String generationId,String jobId) {}
    private record Fx(Long id,BigDecimal rate,Instant updated) {}
    private record Mapping(long product,long revision,BigDecimal price,Long fx,boolean sellable) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public CatalogGenerationWriter(JdbcTemplate jdbc,Clock clock){this.jdbc=jdbc;this.clock=clock;}
    public void lock(){
        jdbc.queryForObject("SELECT revision FROM publication_control WHERE id=1 FOR UPDATE",Long.class);
        jdbc.queryForObject("SELECT revision FROM fx_fetch_control WHERE id=1 FOR UPDATE",Long.class);
    }
    public void requireStable(){
        String state=jdbc.queryForObject("SELECT state FROM publication_control WHERE id=1",String.class);
        if(!List.of("BOOTSTRAP","AVAILABLE").contains(state))throw new CatalogRequestException(409,"CATALOG_PUBLICATION_BUSY","Catalog đang chuyển bản hoặc cần kiểm tra. Vui lòng thử lại sau.");
    }
    public Queued enqueue(){
        lock();requireStable();
        Long current=jdbc.queryForObject("SELECT active_generation_id FROM publication_control WHERE id=1",Long.class);
        var tail=jdbc.queryForList("SELECT generation_id FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED') ORDER BY id DESC LIMIT 1",Long.class);
        Long parent=tail.isEmpty()?current:tail.get(0);
        Long snapshot=jdbc.queryForObject("SELECT last_snapshot_id FROM fx_fetch_control WHERE id=1",Long.class);
        Fx fx=snapshot==null?new Fx(null,null,null):jdbc.queryForObject("SELECT id,rate,source_updated_at FROM fx_snapshots WHERE id=? AND state='VALIDATED' FOR SHARE",(r,n)->new Fx(r.getLong(1),r.getBigDecimal(2),r.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC)),snapshot);
        var mappings=jdbc.query("SELECT p.id,r.id,r.pricing_mode,r.source_price_usd,r.fixed_price_vnd,p.immediate_disabled FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id AND r.product_id=p.id WHERE p.archived_at IS NULL ORDER BY p.id FOR SHARE",(r,n)->{
            var mode=VndPricing.Mode.valueOf(r.getString(3));BigDecimal price=null;Long mappingFx=null;
            try{
                if(mode==VndPricing.Mode.FIXED_VND)price=VndPricing.unitPrice(mode,null,r.getBigDecimal(5),null,null,clock.instant());
                else if(VndPricing.age(fx.updated(),clock.instant())!=VndPricing.FxAge.UNAVAILABLE){price=VndPricing.unitPrice(mode,r.getBigDecimal(4),null,fx.rate(),fx.updated(),clock.instant());mappingFx=fx.id();}
            }catch(FxException e){throw new CatalogRequestException(422,"CATALOG_PRICE_OUT_OF_RANGE","Giá quy đổi cần từ 1 đồng và nằm trong giới hạn lưu trữ. Vui lòng kiểm tra giá sản phẩm.");}
            return new Mapping(r.getLong(1),r.getLong(2),price,mappingFx,price!=null&&!r.getBoolean(6));
        });
        if(mappings.size()>40000)throw new CatalogRequestException(409,"CATALOG_PRODUCT_LIMIT","Catalog đã đạt giới hạn cấu hình; cần kiểm tra trước khi thêm.");
        String generation=UUID.randomUUID().toString(),job=UUID.randomUUID().toString();LocalDateTime now=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        jdbc.update("INSERT INTO catalog_generations(public_id,parent_id,fx_snapshot_id,state,product_count,schema_version,created_at) VALUES(?,?,?,'STAGED',?,'catalog-v1',?)",generation,parent,snapshot,mappings.size(),now);
        long id=jdbc.queryForObject("SELECT id FROM catalog_generations WHERE public_id=?",Long.class,generation);
        jdbc.update("INSERT INTO generation_categories(generation_id,category_id) SELECT ?,id FROM categories WHERE archived_at IS NULL",id);
        jdbc.batchUpdate("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable) VALUES(?,?,?,?,?,?)",mappings,256,(s,m)->{
            s.setLong(1,id);s.setLong(2,m.product());s.setLong(3,m.revision());s.setBigDecimal(4,m.price());if(m.fx()==null)s.setNull(5,Types.BIGINT);else s.setLong(5,m.fx());s.setBoolean(6,m.sellable());
        });
        jdbc.update("INSERT INTO catalog_sync_jobs(public_id,generation_id,state,error_code,next_attempt_at,created_at,updated_at) VALUES(?,?,'QUEUED','SYNC_MANIFEST_PENDING',?,?,?)",job,id,now,now,now);
        return new Queued(generation,job);
    }
}
