package thesis.webplatform.payment;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

public final class VnpayQueryResponseParser {
    public static final int MAX_BYTES=16384;
    private static final Set<String> KEYS=Set.of("vnp_ResponseId","vnp_Command","vnp_ResponseCode","vnp_Message","vnp_TmnCode","vnp_TxnRef","vnp_Amount","vnp_BankCode","vnp_PayDate","vnp_TransactionNo","vnp_TransactionType","vnp_TransactionStatus","vnp_OrderInfo","vnp_PromotionCode","vnp_PromotionAmount","vnp_SecureHash");
    private static final Set<String> STATUSES=Set.of("00","01","02","04","05","06","07","09");
    private static final JsonMapper JSON=JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);
    private final VnpayProtocol protocol;
    private final String terminal;
    public record Result(String responseCode,VnpayProtocol.Notification notification){@Override public String toString(){return "QueryResult[redacted]";}}
    public VnpayQueryResponseParser(VnpayProtocol protocol,String terminal){this.protocol=protocol;this.terminal=terminal;}
    public Result parse(byte[] bytes,String reference,String amountVnd){
        if(bytes==null||bytes.length==0||bytes.length>MAX_BYTES)throw error("VNPAY_QUERY_SIZE_INVALID");
        var fields=new HashMap<String,String>();
        try{
            String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            var root=JSON.readTree(text);if(root==null||!root.isObject()||root.size()>KEYS.size())throw error("VNPAY_QUERY_RESPONSE_INVALID");
            for(var entry:root.properties()){
                if(!KEYS.contains(entry.getKey())||!entry.getValue().isString())throw error("VNPAY_QUERY_RESPONSE_INVALID");
                String value=entry.getValue().asString();
                if(value.codePointCount(0,value.length())>256||value.codePoints().anyMatch(c->Character.isISOControl(c)||c>=0xD800&&c<=0xDFFF)||value.contains("|"))throw error("VNPAY_QUERY_RESPONSE_INVALID");
                fields.put(entry.getKey(),value);
            }
        }catch(VnpayQueryException error){throw error;}catch(Exception error){throw error("VNPAY_QUERY_RESPONSE_INVALID");}
        if(!protocol.verifyQueryResponse(fields))throw error("VNPAY_QUERY_SIGNATURE_INVALID");
        required(fields,"vnp_ResponseId","[A-Za-z0-9]{1,32}");
        String command=fields.getOrDefault("vnp_Command","");if(!command.isEmpty()&&!command.equals("querydr"))throw error("VNPAY_QUERY_CORRELATION_INVALID");
        if(!terminal.equals(fields.get("vnp_TmnCode"))||!Objects.equals(reference,fields.get("vnp_TxnRef")))throw error("VNPAY_QUERY_CORRELATION_INVALID");
        String amount=required(fields,"vnp_Amount","[0-9]{1,12}");
        try{if(new BigDecimal(amount).compareTo(new BigDecimal(amountVnd).multiply(new BigDecimal("100")))!=0)throw error("VNPAY_QUERY_AMOUNT_INVALID");}catch(NumberFormatException error){throw error("VNPAY_QUERY_AMOUNT_INVALID");}
        String response=required(fields,"vnp_ResponseCode","[0-9]{2}");required(fields,"vnp_Message",".{1,255}");required(fields,"vnp_OrderInfo",".{1,255}");
        // A signed query error is not a verified payment result, even if other fields say success.
        if(!response.equals("00"))return new Result(response,null);
        if(!required(fields,"vnp_TransactionType","[0-9]{2}").equals("01"))throw error("VNPAY_QUERY_TYPE_UNSUPPORTED");
        String status=required(fields,"vnp_TransactionStatus","[0-9]{2}");if(!STATUSES.contains(status))throw error("VNPAY_QUERY_STATUS_UNSUPPORTED");
        String transaction=required(fields,"vnp_TransactionNo","[0-9]{1,15}");required(fields,"vnp_BankCode","[A-Za-z0-9]{3,20}");
        optional(fields,"vnp_PromotionCode","[0-9]{1,12}");optional(fields,"vnp_PromotionAmount","[0-9]{1,12}");
        Instant paid=null;String date=fields.getOrDefault("vnp_PayDate","");
        if(!date.isEmpty()){
            if(!date.matches("[0-9]{14}"))throw error("VNPAY_QUERY_RESPONSE_INVALID");
            try{paid=LocalDateTime.parse(date,DATE).toInstant(ZoneOffset.ofHours(7));}catch(DateTimeException error){throw error("VNPAY_QUERY_RESPONSE_INVALID");}
        }
        return new Result(response,new VnpayProtocol.Notification(reference,amount,"00",status,transaction,paid));
    }
    private static String required(Map<String,String> fields,String key,String pattern){var value=fields.get(key);if(value==null||!value.matches(pattern))throw error("VNPAY_QUERY_RESPONSE_INVALID");return value;}
    private static void optional(Map<String,String> fields,String key,String pattern){var value=fields.get(key);if(value!=null&&!value.isEmpty()&&!value.matches(pattern))throw error("VNPAY_QUERY_RESPONSE_INVALID");}
    private static VnpayQueryException error(String code){return new VnpayQueryException(code);}
}
