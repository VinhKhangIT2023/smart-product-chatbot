package thesis.webplatform.pricing;

import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FxSnapshotService {
    public record Claim(String owner,long revision) {}
    public record StageReceipt(String generationId,String fxSnapshotId,long productCount,String outcome) {}
    private record Control(String state,long revision,String owner,LocalDateTime leaseUntil,LocalDateTime nextAttempt,
                           int failures,Long snapshot,boolean stagePending,Long generation) {}
    private record Product(long id,long revision,String mode,BigDecimal usd,BigDecimal fixed,boolean disabled) {}
    private record Mapping(long product,long revision,BigDecimal price,Long fx,boolean sellable) {}
    private final JdbcTemplate jdbc;
    private final Clock clock;
    public FxSnapshotService(JdbcTemplate jdbc,Clock clock){this.jdbc=jdbc;this.clock=clock;}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private Control control(){
        return jdbc.queryForObject("SELECT state,revision,lease_owner,lease_until,next_attempt_at,failure_count,last_snapshot_id,stage_pending,last_generation_id FROM fx_fetch_control WHERE id=1 FOR UPDATE",
                (r,n)->new Control(r.getString(1),r.getLong(2),r.getString(3),r.getObject(4,LocalDateTime.class),r.getObject(5,LocalDateTime.class),r.getInt(6),(Long)r.getObject(7),r.getBoolean(8),(Long)r.getObject(9)));
    }
    @Transactional
    public Optional<Claim> claimDue(){
        var c=control();LocalDateTime now=now();
        if(c.state().equals("FETCHING") && c.leaseUntil().isAfter(now) || c.state().equals("IDLE") && c.nextAttempt().isAfter(now))return Optional.empty();
        String owner=UUID.randomUUID().toString();
        jdbc.update("UPDATE fx_fetch_control SET state='FETCHING',revision=revision+1,lease_owner=?,lease_until=?,last_attempt_at=?,failure_count=? WHERE id=1",
                owner,now.plusSeconds(60),now,c.failures()>=3?0:c.failures());
        return Optional.of(new Claim(owner,c.revision()+1));
    }
    private boolean current(Control c,Claim claim,LocalDateTime now){return c.state().equals("FETCHING")&&claim.owner().equals(c.owner())&&claim.revision()==c.revision()&&c.leaseUntil().isAfter(now);}
    @Transactional
    public boolean accept(Claim claim,FxResponseParser.Fetched fetched){
        var c=control();LocalDateTime now=now();if(!current(c,claim,now))return false;
        if(fetched.rate()==null||fetched.rate().signum()<=0||fetched.rate().stripTrailingZeros().scale()>12||fetched.rate().precision()-fetched.rate().scale()>12
                ||VndPricing.age(fetched.sourceUpdatedAt(),clock.instant())==VndPricing.FxAge.UNAVAILABLE
                ||fetched.fetchedAt().isAfter(clock.instant())||fetched.nextUpdateAt()==null||!fetched.nextUpdateAt().isAfter(fetched.sourceUpdatedAt())
                ||fetched.responseHash()==null||!fetched.responseHash().matches("[0-9a-f]{64}"))throw new FxException("FX_SNAPSHOT_INVALID");
        var existing=jdbc.query("SELECT id,rate FROM fx_snapshots WHERE provider=? AND source_updated_at=? AND response_hash=? FOR UPDATE",
                (r,n)->new Object[]{r.getLong(1),r.getBigDecimal(2)},FxResponseParser.PROVIDER,utc(fetched.sourceUpdatedAt()),fetched.responseHash());
        long id;
        if(existing.isEmpty())id=insert("INSERT INTO fx_snapshots(public_id,provider,base,quote,rate,source_updated_at,next_update_at,fetched_at,response_hash,state,provider_uri,time_eol_unix) VALUES(?,?,'USD','VND',?,?,?,?,?,'VALIDATED',?,?)",
                UUID.randomUUID().toString(),FxResponseParser.PROVIDER,fetched.rate(),utc(fetched.sourceUpdatedAt()),utc(fetched.nextUpdateAt()),utc(fetched.fetchedAt()),fetched.responseHash(),FxResponseParser.PROVIDER_URI,fetched.eolUnix());
        else{
            id=(long)existing.get(0)[0];
            if(((BigDecimal)existing.get(0)[1]).compareTo(fetched.rate())!=0)throw new FxException("FX_SNAPSHOT_CONFLICT");
        }
        // Fetching the same response never changes its original fetched_at or age.
        LocalDateTime next=utc(fetched.nextUpdateAt());if(next.isBefore(now.plusHours(1)))next=now.plusHours(1);
        jdbc.update("UPDATE fx_fetch_control SET state='IDLE',revision=revision+1,lease_owner=NULL,lease_until=NULL,failure_count=0,error_code=NULL,next_attempt_at=?,last_snapshot_id=?,stage_pending=TRUE WHERE id=1",next,id);
        return true;
    }
    @Transactional
    public void fail(Claim claim,String code){
        var c=control();LocalDateTime now=now();if(!current(c,claim,now))return;
        String safe=code!=null&&code.matches("FX_[A-Z_]{1,58}")?code:"FX_FETCH_FAILED";
        int failures=Math.min(3,c.failures()+1);
        jdbc.update("UPDATE fx_fetch_control SET state='IDLE',revision=revision+1,lease_owner=NULL,lease_until=NULL,failure_count=?,error_code=?,next_attempt_at=? WHERE id=1",failures,safe,failures>=3?now.plusDays(1):now.plusHours(1));
    }
    @Transactional
    public Optional<StageReceipt> stageLatest(){
        // Catalog writer order is publication -> FX control -> generation/mapping; HTTP holds neither lock.
        var publication=jdbc.queryForObject("SELECT state,active_generation_id FROM publication_control WHERE id=1 FOR UPDATE",(r,n)->new Object[]{r.getString(1),(Long)r.getObject(2)});
        var c=control();
        if(!c.state().equals("IDLE")||!c.stagePending()||c.snapshot()==null||!List.of("BOOTSTRAP","AVAILABLE").contains(publication[0]))return Optional.empty();
        var fx=jdbc.queryForObject("SELECT public_id,rate,source_updated_at FROM fx_snapshots WHERE id=? AND state='VALIDATED'",(r,n)->new Object[]{r.getString(1),r.getBigDecimal(2),r.getObject(3,LocalDateTime.class)},c.snapshot());
        Instant source=((LocalDateTime)fx[2]).toInstant(ZoneOffset.UTC);BigDecimal rate=(BigDecimal)fx[1];
        var tail=jdbc.queryForList("SELECT generation_id FROM catalog_sync_jobs WHERE state NOT IN ('DONE','SUPERSEDED') ORDER BY id DESC LIMIT 1",Long.class);
        // Background refresh waits for history; never create a child mapping
        // ahead of an unresolved FIFO head (including FAILED).
        if(!tail.isEmpty())return Optional.empty();
        Long parent=tail.isEmpty()?(Long)publication[1]:tail.get(0);
        var products=jdbc.query("SELECT p.id,p.desired_revision_id,r.pricing_mode,r.source_price_usd,r.fixed_price_vnd,p.immediate_disabled FROM products p JOIN product_revisions r ON r.id=p.desired_revision_id AND r.product_id=p.id WHERE p.archived_at IS NULL ORDER BY p.product_id FOR SHARE",
                (r,n)->new Product(r.getLong(1),r.getLong(2),r.getString(3),r.getBigDecimal(4),r.getBigDecimal(5),r.getBoolean(6)));
        if(products.isEmpty())return Optional.empty();
        var expected=new ArrayList<Mapping>(products.size());
        for(var product:products){
            var mode=VndPricing.Mode.valueOf(product.mode());BigDecimal price=null;Long snapshot=null;
            if(mode==VndPricing.Mode.FIXED_VND)price=VndPricing.unitPrice(mode,null,product.fixed(),null,null,clock.instant());
            else if(VndPricing.age(source,clock.instant())!=VndPricing.FxAge.UNAVAILABLE){price=VndPricing.unitPrice(mode,product.usd(),null,rate,source,clock.instant());snapshot=c.snapshot();}
            expected.add(new Mapping(product.id(),product.revision(),price,snapshot,price!=null&&!product.disabled()));
        }
        if(parent!=null&&Objects.equals(jdbc.queryForObject("SELECT fx_snapshot_id FROM catalog_generations WHERE id=?",Long.class,parent),c.snapshot())&&matches(parent,expected)){
            jdbc.update("UPDATE fx_fetch_control SET stage_pending=FALSE,last_generation_id=?,revision=revision+1 WHERE id=1",parent);
            return Optional.empty();
        }
        var candidates=jdbc.query("SELECT id,public_id FROM catalog_generations WHERE fx_snapshot_id=? AND parent_id <=> ? AND state='STAGED' ORDER BY id DESC LIMIT 1 FOR UPDATE",
                (r,n)->new Object[]{r.getLong(1),r.getString(2)},c.snapshot(),parent);
        long generation;String publicId;String outcome;
        if(!candidates.isEmpty()&&matches((long)candidates.get(0)[0],expected)){
            generation=(long)candidates.get(0)[0];publicId=(String)candidates.get(0)[1];outcome="REUSED_STAGED";
        }else{
            publicId=UUID.randomUUID().toString();
            generation=insert("INSERT INTO catalog_generations(public_id,parent_id,fx_snapshot_id,state,product_count,schema_version,created_at) VALUES(?,?,?,'STAGED',?,'catalog-v1',?)",publicId,parent,c.snapshot(),products.size(),now());
            jdbc.update("INSERT INTO generation_categories(generation_id,category_id) SELECT ?,id FROM categories WHERE archived_at IS NULL",generation);
            jdbc.batchUpdate("INSERT INTO generation_products(generation_id,product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable) VALUES(?,?,?,?,?,?)",expected,256,
                    (s,m)->{s.setLong(1,generation);s.setLong(2,m.product());s.setLong(3,m.revision());s.setBigDecimal(4,m.price());if(m.fx()==null)s.setNull(5,Types.BIGINT);else s.setLong(5,m.fx());s.setBoolean(6,m.sellable());});
            outcome="CREATED_STAGED";
        }
        jdbc.update("UPDATE fx_fetch_control SET stage_pending=FALSE,last_generation_id=?,revision=revision+1 WHERE id=1",generation);
        return Optional.of(new StageReceipt(publicId,(String)fx[0],products.size(),outcome));
    }
    private boolean matches(long generation,List<Mapping> expected){
        if(jdbc.queryForObject("SELECT COUNT(*) FROM categories c LEFT JOIN generation_categories gc ON gc.category_id=c.id AND gc.generation_id=? WHERE c.archived_at IS NULL AND gc.category_id IS NULL",Long.class,generation)!=0
                ||jdbc.queryForObject("SELECT COUNT(*) FROM generation_categories WHERE generation_id=?",Long.class,generation).longValue()!=jdbc.queryForObject("SELECT COUNT(*) FROM categories WHERE archived_at IS NULL",Long.class).longValue())return false;
        var actual=jdbc.query("SELECT product_id,revision_id,effective_price_vnd,fx_snapshot_id,sellable FROM generation_products WHERE generation_id=? ORDER BY product_id",
                (r,n)->new Mapping(r.getLong(1),r.getLong(2),r.getBigDecimal(3),(Long)r.getObject(4),r.getBoolean(5)),generation);
        var sorted=expected.stream().sorted(Comparator.comparingLong(Mapping::product)).toList();
        if(actual.size()!=sorted.size())return false;
        for(int i=0;i<actual.size();i++){
            var a=actual.get(i);var b=sorted.get(i);
            if(a.product()!=b.product()||a.revision()!=b.revision()||!Objects.equals(a.fx(),b.fx())||a.sellable()!=b.sellable()
                    ||(a.price()==null?b.price()!=null:b.price()==null||a.price().compareTo(b.price())!=0))return false;
        }
        return true;
    }
    private long insert(String sql,Object...args){
        var key=new GeneratedKeyHolder();jdbc.update(connection->{var statement=connection.prepareStatement(sql,Statement.RETURN_GENERATED_KEYS);for(int i=0;i<args.length;i++)statement.setObject(i+1,args[i]);return statement;},key);return Objects.requireNonNull(key.getKey()).longValue();
    }
    private static LocalDateTime utc(Instant time){return LocalDateTime.ofInstant(time,ZoneOffset.UTC);}
}
