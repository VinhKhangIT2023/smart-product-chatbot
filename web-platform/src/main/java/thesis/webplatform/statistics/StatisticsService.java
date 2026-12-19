package thesis.webplatform.statistics;

import java.math.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import thesis.webplatform.account.AccountPrincipal;

/** Aggregate only. No user content, identity, individual IDs, expiry writes or provider calls. */
@Service
public class StatisticsService {
    public record Chat(String conversations_created,String turns_received,Map<String,String> states,String turns_with_recommendations,String recommendations_returned,String valid_cards,String error_turns) {}
    public record Feedback(String total,String suitable,String suitable_ratio,String scope) {}
    public record Latency(String sample_count,String missing_count,String mean_ms,String median_ms,String p95_ms) {}
    public record Timing(String scope,String p95_method,Latency completed,Latency failed) {}
    public record TraceCoverage(String mode_unknown,String config_missing,String test_case_missing,String hard_constraints_missing) {}
    public record Paid(String count,String amount_vnd) {}
    public record Orders(String orders_created,Map<String,String> current_states,Paid confirmed,Paid ready,Paid exceptions,String order_scope,String paid_scope) {}
    public record Snapshot(String from,String to,String timezone,Chat chat,Feedback feedback,Timing timing,TraceCoverage trace_coverage,Orders orders) {}
    private static final String TURN_RANGE=" received_at>=? AND received_at<? ";
    private final JdbcTemplate jdbc;
    public StatisticsService(JdbcTemplate jdbc){this.jdbc=jdbc;}

    // A current authorization locking read needs normal transaction access mode.
    // Every business-data query below is nonlocking; this service performs no writes.
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public Snapshot read(AccountPrincipal account,StatisticsRange range){
        authorize(account);if(range==null)throw StatisticsRange.invalid();
        var states=states("chat_turns","status",TURN_RANGE,range,List.of("PROCESSING","COMPLETED","REJECTED","FAILED","UNKNOWN"));
        var chat=new Chat(count("SELECT COUNT(*) FROM conversations WHERE created_at>=? AND created_at<?",range),
            count("SELECT COUNT(*) FROM chat_turns WHERE"+TURN_RANGE,range),states,
            count("SELECT COUNT(*) FROM chat_turns t WHERE"+TURN_RANGE+"AND EXISTS(SELECT 1 FROM turn_recommendations r WHERE r.turn_id=t.id)",range),
            count("SELECT COUNT(*) FROM turn_recommendations r JOIN chat_turns t ON t.id=r.turn_id WHERE"+TURN_RANGE,range),
            count("SELECT COUNT(*) FROM turn_recommendations r JOIN chat_turns t ON t.id=r.turn_id WHERE"+TURN_RANGE+"AND r.validation_state='VALID' AND r.card_snapshot_json IS NOT NULL",range),
            count("SELECT COUNT(*) FROM chat_turns WHERE"+TURN_RANGE+"AND (status IN ('UNKNOWN','REJECTED','FAILED') OR error_code IS NOT NULL)",range));
        var feedback=jdbc.queryForObject("SELECT COUNT(*),COALESCE(SUM(f.suitable),0) FROM product_feedback f JOIN chat_turns t ON t.id=f.turn_id WHERE"+TURN_RANGE,
            (r,n)->{long total=r.getLong(1),suitable=r.getLong(2);return new Feedback(Long.toString(total),Long.toString(suitable),total==0?null:BigDecimal.valueOf(suitable).divide(BigDecimal.valueOf(total),6,RoundingMode.HALF_UP).toPlainString(),"CURRENT_CHOICES_ON_TURNS_RECEIVED_IN_RANGE");},range.start(),range.end());
        var timing=new Timing("AI_HTTP_AND_DECODE_MONOTONIC_MS","NEAREST_RANK",latency(range,"status='COMPLETED'"),latency(range,"status IN ('UNKNOWN','REJECTED','FAILED')"));
        var coverage=jdbc.queryForObject("SELECT COALESCE(SUM(mode='UNKNOWN'),0),COALESCE(SUM(config_reference IS NULL),0),COALESCE(SUM(test_case_id IS NULL),0),COALESCE(SUM(hard_constraints_json IS NULL),0) FROM chat_turns WHERE"+TURN_RANGE,
            (r,n)->new TraceCoverage(Long.toString(r.getLong(1)),Long.toString(r.getLong(2)),Long.toString(r.getLong(3)),Long.toString(r.getLong(4))),range.start(),range.end());
        var orderStates=states("orders","payment_state"," created_at>=? AND created_at<? ",range,List.of("PENDING","SUCCEEDED","FAILED","CANCELLED","EXPIRED"));
        var ready=paid(range,"READY");var exceptions=paid(range,"PAYMENT_EXCEPTION");
        var confirmed=new Paid(new BigInteger(ready.count()).add(new BigInteger(exceptions.count())).toString(),new BigDecimal(ready.amount_vnd()).add(new BigDecimal(exceptions.amount_vnd())).toPlainString());
        var orders=new Orders(count("SELECT COUNT(*) FROM orders WHERE created_at>=? AND created_at<?",range),orderStates,confirmed,ready,exceptions,"CREATED_IN_RANGE_CURRENT_PERSISTED_STATE","SANDBOX_SUCCEEDED_AT_IN_RANGE");
        return new Snapshot(range.from().toString(),range.to().toString(),"UTC",chat,feedback,timing,coverage,orders);
    }
    private String count(String sql,StatisticsRange range){return Long.toString(jdbc.queryForObject(sql,Long.class,range.start(),range.end()));}
    private Map<String,String> states(String table,String field,String predicate,StatisticsRange range,List<String> expected){
        var result=new LinkedHashMap<String,String>();for(String state:expected)result.put(state,"0");
        var rows=jdbc.query("SELECT "+field+",COUNT(*) FROM "+table+" WHERE"+predicate+"GROUP BY "+field,(r,n)->Map.entry(r.getString(1),Long.toString(r.getLong(2))),range.start(),range.end());
        for(var row:rows)result.put(row.getKey(),row.getValue());
        return Collections.unmodifiableMap(result);
    }
    private Latency latency(StatisticsRange range,String state){
        String where=" FROM chat_turns WHERE"+TURN_RANGE+"AND "+state;
        var aggregate=jdbc.queryForMap("SELECT COUNT(*) total,COUNT(duration_ms) samples,AVG(duration_ms) mean"+where,range.start(),range.end());
        long total=((Number)aggregate.get("total")).longValue(),samples=((Number)aggregate.get("samples")).longValue();
        if(samples==0)return new Latency("0",Long.toString(total),null,null,null);
        // SQL offsets retain the entire cohort without loading every measured value into memory.
        var middle=jdbc.queryForList("SELECT duration_ms"+where+" AND duration_ms IS NOT NULL ORDER BY duration_ms,id LIMIT ? OFFSET ?",Long.class,range.start(),range.end(),samples%2==0?2:1,(samples-1)/2);
        BigDecimal median=middle.stream().map(BigDecimal::valueOf).reduce(BigDecimal.ZERO,BigDecimal::add).divide(BigDecimal.valueOf(middle.size()));
        long p95Offset=BigDecimal.valueOf(samples).multiply(new BigDecimal("0.95")).setScale(0,RoundingMode.CEILING).longValueExact()-1;
        long p95=jdbc.queryForObject("SELECT duration_ms"+where+" AND duration_ms IS NOT NULL ORDER BY duration_ms,id LIMIT 1 OFFSET ?",Long.class,range.start(),range.end(),p95Offset);
        return new Latency(Long.toString(samples),Long.toString(total-samples),((BigDecimal)aggregate.get("mean")).setScale(3,RoundingMode.HALF_UP).toPlainString(),median.toPlainString(),Long.toString(p95));
    }
    private Paid paid(StatisticsRange range,String fulfillment){
        return jdbc.queryForObject("SELECT COUNT(*),COALESCE(SUM(p.amount_vnd),0) FROM payment_attempts p JOIN orders o ON o.id=p.order_id WHERE p.state='SUCCEEDED' AND o.payment_state='SUCCEEDED' AND o.fulfillment_state=? AND p.succeeded_at>=? AND p.succeeded_at<?",
            (r,n)->new Paid(Long.toString(r.getLong(1)),r.getBigDecimal(2).toPlainString()),fulfillment,range.start(),range.end());
    }
    private void authorize(AccountPrincipal account){
        if(account==null)throw session();
        var rows=jdbc.query("SELECT role,locked,email_verified_at IS NOT NULL,must_change_password,security_revision FROM accounts WHERE id=? FOR SHARE",
            (r,n)->new Object[]{r.getString(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getLong(5)},account.id());
        if(rows.isEmpty())throw session();var row=rows.get(0);
        if(!account.role().name().equals(row[0])||(boolean)row[1]||!(boolean)row[2]||account.mustChangePassword()!=(boolean)row[3]||account.securityRevision()!=(long)row[4])throw session();
        if(account.mustChangePassword())throw new StatisticsRequestException(403,"PASSWORD_CHANGE_REQUIRED","Vui lòng đổi mật khẩu trước khi tiếp tục.");
        if(!"ADMIN".equals(row[0]))throw new StatisticsRequestException(403,"ACCESS_DENIED","Bạn không có quyền xem thống kê quản trị.");
    }
    private static StatisticsRequestException session(){return new StatisticsRequestException(401,"AUTHENTICATION_REQUIRED","Phiên đăng nhập không còn hiệu lực; vui lòng đăng nhập lại.");}
}
