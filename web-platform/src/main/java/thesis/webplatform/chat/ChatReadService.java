package thesis.webplatform.chat;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.*;
import thesis.webplatform.catalog.CatalogReadService;

/** Owner-only reads from stored turn snapshots; never refresh historical prices from today's catalog. */
@Service
public class ChatReadService {
    public record Recommendation(int returned_rank,String match_type,String near_reason,BigDecimal similarity_score,CatalogReadService.Card card,Boolean suitable) {
        @Override public String toString(){return "ChatRecommendationView[redacted]";}
    }
    public record Result(String reply,String action,JsonNode slots,boolean context_changed,int actual_count,int valid_count,List<Recommendation> recommendations,List<String> warnings,JsonNode hard_constraints,Integer protocol_version) {
        public Result {slots=slots.deepCopy();recommendations=List.copyOf(recommendations);warnings=List.copyOf(warnings);hard_constraints=hard_constraints==null?null:hard_constraints.deepCopy();}
        @Override public JsonNode slots(){return slots.deepCopy();}
        @Override public JsonNode hard_constraints(){return hard_constraints==null?null:hard_constraints.deepCopy();}
        @Override public String toString(){return "ChatResultView[redacted]";}
    }
    public record Turn(String conversation_id,String client_turn_id,String turn_no,String request_id,String status,String message,Result result,String error_code,LocalDateTime received_at,LocalDateTime completed_at) {
        @Override public String toString(){return "ChatTurnRead[redacted]";}
    }
    public record Page(String conversation_id,String conversation_state,String previous_conversation_id,String replacement_conversation_id,List<Turn> items,String next_after_turn_no) {
        public Page {items=List.copyOf(items);}
        @Override public String toString(){return "ChatTurnPage[redacted]";}
    }
    private record Row(long id,String client,long number,String request,String state,String message,String reply,String action,String slots,boolean changed,boolean sourceError,String error,LocalDateTime received,LocalDateTime completed,String hard,String trace,Integer protocol) {}
    private final JdbcTemplate jdbc;
    private final ConversationService conversations;
    private final ObjectMapper json;
    public ChatReadService(JdbcTemplate jdbc,ConversationService conversations,ObjectMapper json){this.jdbc=jdbc;this.conversations=conversations;this.json=json;}
    @Transactional(readOnly=true)
    public Turn read(ChatOwner owner,String conversation,String client) {
        conversations.read(owner,conversation);canonical(client);
        var rows=jdbc.query(select()+" WHERE c.public_id=? AND t.client_turn_id=?",this::row,conversation,client);
        if(rows.size()!=1)throw ChatOwner.missing();return view(conversation,rows.get(0));
    }
    @Transactional(readOnly=true)
    public Page list(ChatOwner owner,String conversation,long after,int limit) {
        if(after<0||limit<1||limit>50)throw invalid();var metadata=conversations.read(owner,conversation);
        var rows=jdbc.query(select()+" WHERE c.public_id=? AND t.turn_no>? ORDER BY t.turn_no LIMIT ?",this::row,conversation,after,limit+1);
        boolean more=rows.size()>limit;if(more)rows=rows.subList(0,limit);
        var items=rows.stream().map(row->view(conversation,row)).toList();return new Page(conversation,metadata.state(),metadata.previous_conversation_id(),metadata.replacement_conversation_id(),items,more?items.get(items.size()-1).turn_no():null);
    }
    private static String select(){return "SELECT t.id,t.client_turn_id,t.turn_no,t.request_id,t.status,t.input_message,t.reply_safe,t.action,t.slots_json,t.context_changed,t.source_error_marker,t.error_code,t.received_at,t.completed_at,t.hard_constraints_json,t.trace_safe_json,t.protocol_version FROM chat_turns t JOIN conversations c ON c.id=t.conversation_id";}
    private Row row(java.sql.ResultSet r,int n)throws java.sql.SQLException {
        return new Row(r.getLong(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),r.getString(8),r.getString(9),r.getBoolean(10),r.getBoolean(11),r.getString(12),r.getObject(13,LocalDateTime.class),r.getObject(14,LocalDateTime.class),r.getString(15),r.getString(16),r.getObject(17)==null?null:r.getInt(17));
    }
    private Turn view(String conversation,Row row) {
        Result result=null;
        if("COMPLETED".equals(row.state())) {
            var recommendations=jdbc.query("SELECT r.returned_rank,r.match_type,r.near_reason,r.similarity_score,r.card_snapshot_json,f.suitable FROM turn_recommendations r LEFT JOIN product_feedback f ON f.turn_id=r.turn_id AND f.returned_product_id=r.returned_product_id WHERE r.turn_id=? ORDER BY r.returned_rank",(r,n)->{
                var card=r.getString(5);Boolean suitable=r.getObject(6)==null?null:r.getBoolean(6);return new Recommendation(r.getInt(1),r.getString(2),r.getString(3),r.getBigDecimal(4),card==null?null:json.readValue(card,CatalogReadService.Card.class),suitable);
            },row.id());
            var cards=recommendations.stream().filter(r->r.card()!=null).toList();var warnings=new ArrayList<String>();
            if(cards.size()!=recommendations.size())warnings.add("Một số ID được trả về không có thẻ catalog hợp lệ; không thể dùng để mua hàng.");
            if(row.changed())warnings.add("Ngữ cảnh tư vấn đã đổi; các nhu cầu trước có thể không còn trong phiên AI hiện tại.");
            if(row.sourceError())warnings.add("Dịch vụ chưa trả được phản hồi đầy đủ; vui lòng bắt đầu cuộc tư vấn mới.");
            if(row.trace()!=null){var trace=json.readTree(row.trace());for(var warning:trace.path("warnings")){
                String message=switch(warning.asString()){
                    case "PARTIAL_VERIFICATION"->"Chỉ hiển thị những mẫu có bằng chứng kiểm tra hợp lệ; một số ứng viên chưa xác minh được.";
                    case "MISSING_CATALOG_FACTS"->"Catalog còn thiếu một số thuộc tính; thông tin thiếu chưa được xem là đã đáp ứng nhu cầu.";
                    case "NEAR_MATCH"->"Có gợi ý được nới một tiêu chí; xem giới hạn tại từng thẻ.";
                    case "NO_VERIFIED_MATCH"->"Chưa xác minh được mẫu đáp ứng đủ nhu cầu trong các ứng viên vừa tìm.";
                    case "SCOPED_EXHAUSTED"->"Chưa có mẫu khác trong phạm vi đã tìm; bạn có thể đổi tiêu chí.";
                    case "CONTEXT_CHANGED"->"Ngữ cảnh tư vấn đã đổi; bắt đầu cuộc mới để tiếp tục.";
                    case "RERANKER_OFF_CPU_CHECKPOINT"->"Kết quả mô phỏng để kiểm tích hợp; chưa gọi mô hình AI thật hoặc đánh giá chất lượng.";
                    default->null;
                };if(message!=null&&!warnings.contains(message))warnings.add(message);
            }}
            result=new Result(row.reply(),row.action(),json.readTree(row.slots()),row.changed(),recommendations.size(),cards.size(),cards,warnings,row.hard()==null?null:json.readTree(row.hard()),row.protocol());
        }
        return new Turn(conversation,row.client(),Long.toString(row.number()),row.request(),row.state(),row.message(),result,row.error(),row.received(),row.completed());
    }
    private static void canonical(String id){try{if(id==null||!UUID.fromString(id).toString().equals(id))throw ChatOwner.missing();}catch(IllegalArgumentException e){throw ChatOwner.missing();}}
    static ChatRequestException invalid(){return new ChatRequestException(422,"INVALID_CHAT_QUERY","Tham số đọc hội thoại chưa hợp lệ.");}
}
