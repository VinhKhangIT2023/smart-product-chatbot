package thesis.webplatform.payment;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Pure sandbox wire protocol; not a gateway bean or a payment-state authority. */
public final class VnpayProtocol {
    public static final int MAX_QUERY_BYTES=4096;
    private static final Set<String> IPN_KEYS=Set.of("vnp_TmnCode","vnp_Amount","vnp_BankCode","vnp_BankTranNo","vnp_CardType","vnp_PayDate","vnp_OrderInfo","vnp_TransactionNo","vnp_ResponseCode","vnp_TransactionStatus","vnp_TxnRef","vnp_SecureHash","vnp_SecureHashType");
    private static final List<String> QUERY_REQUEST=List.of("vnp_RequestId","vnp_Version","vnp_Command","vnp_TmnCode","vnp_TxnRef","vnp_TransactionDate","vnp_CreateDate","vnp_IpAddr","vnp_OrderInfo");
    private static final List<String> QUERY_RESPONSE=List.of("vnp_ResponseId","vnp_Command","vnp_ResponseCode","vnp_Message","vnp_TmnCode","vnp_TxnRef","vnp_Amount","vnp_BankCode","vnp_PayDate","vnp_TransactionNo","vnp_TransactionType","vnp_TransactionStatus","vnp_OrderInfo","vnp_PromotionCode","vnp_PromotionAmount");
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);
    private final String terminal;
    private final byte[] secret;

    public enum Error { SCHEMA_INVALID, SIGNATURE_INVALID, TERMINAL_MISMATCH }
    public static final class Invalid extends RuntimeException {
        private final Error code;
        public Invalid(Error code){super(code.name());this.code=code;}
        public Error code(){return code;}
    }
    public record Notification(String reference,String wireAmount,String responseCode,String transactionStatus,String transactionNo,Instant paidAt) {
        public boolean successful(){return responseCode.equals("00")&&transactionStatus.equals("00");}
        @Override public String toString(){return "VnpayNotification[redacted]";}
    }
    public VnpayProtocol(String terminal,String secret) {
        if(terminal==null||!terminal.matches("[A-Za-z0-9]{8}")||secret==null||secret.length()<16||secret.length()>1024||secret.chars().anyMatch(c->c<33||c>126))throw new IllegalArgumentException("VNPAY_CONFIG_INVALID");
        this.terminal=terminal;this.secret=secret.getBytes(StandardCharsets.UTF_8);
    }
    @Override public String toString(){return "VnpayProtocol[redacted]";}

    /** PAY/IPN form encoding, sorted names; empty fields and hash/type are excluded as in provider sample. */
    static String payCanonical(Map<String,String> fields) {
        var sorted=new TreeMap<String,String>(fields);
        var parts=new ArrayList<String>();
        sorted.forEach((key,value)->{if(!key.equals("vnp_SecureHash")&&!key.equals("vnp_SecureHashType")&&value!=null&&!value.isEmpty())parts.add(form(key)+"="+form(value));});
        return String.join("&",parts);
    }
    public String signPay(Map<String,String> fields){return sign(payCanonical(fields));}
    public String signQueryRequest(Map<String,String> fields){return sign(pipe(fields,QUERY_REQUEST));}
    public boolean verifyQueryResponse(Map<String,String> fields){return verify(pipe(fields,QUERY_RESPONSE),fields.get("vnp_SecureHash"));}

    /** Signature is checked before interpreting any business status; caller must still compare ref/amount in a TX. */
    public Notification notification(String rawQuery) {
        var fields=parseQuery(rawQuery);
        if(!verify(payCanonical(fields),fields.get("vnp_SecureHash")))throw new Invalid(Error.SIGNATURE_INVALID);
        if(!terminal.equals(fields.get("vnp_TmnCode")))throw new Invalid(Error.TERMINAL_MISMATCH);
        String reference=required(fields,"vnp_TxnRef","[A-Za-z0-9]{1,100}");
        String amount=required(fields,"vnp_Amount","[0-9]{1,12}");
        String response=required(fields,"vnp_ResponseCode","[0-9]{2}");
        String status=required(fields,"vnp_TransactionStatus","[0-9]{2}");
        String transaction=required(fields,"vnp_TransactionNo","[0-9]{1,15}");
        required(fields,"vnp_OrderInfo",".{1,255}");
        optional(fields,"vnp_BankCode","[A-Za-z0-9]{3,20}");
        optional(fields,"vnp_BankTranNo",".{1,255}");
        optional(fields,"vnp_CardType","[A-Za-z0-9]{2,20}");
        optional(fields,"vnp_SecureHashType","(?i)HMACSHA512");
        Instant paid=null;
        String date=fields.get("vnp_PayDate");
        if(date!=null&&!date.isEmpty()){
            if(!date.matches("[0-9]{14}"))throw new Invalid(Error.SCHEMA_INVALID);
            try{paid=LocalDateTime.parse(date,DATE).toInstant(ZoneOffset.ofHours(7));}catch(DateTimeException e){throw new Invalid(Error.SCHEMA_INVALID);}
        }
        return new Notification(reference,amount,response,status,transaction,paid);
    }
    static Map<String,String> parseQuery(String raw) {
        if(raw==null||raw.isEmpty()||raw.length()>MAX_QUERY_BYTES||raw.chars().anyMatch(c->c<33||c>126))throw new Invalid(Error.SCHEMA_INVALID);
        String[] pairs=raw.split("&",-1);
        if(pairs.length>IPN_KEYS.size())throw new Invalid(Error.SCHEMA_INVALID);
        var fields=new LinkedHashMap<String,String>();
        for(String pair:pairs){
            int equals=pair.indexOf('=');
            if(equals<=0)throw new Invalid(Error.SCHEMA_INVALID);
            String name=decode(pair.substring(0,equals)),value=decode(pair.substring(equals+1));
            if(!IPN_KEYS.contains(name)||fields.putIfAbsent(name,value)!=null||value.codePointCount(0,value.length())>256||value.codePoints().anyMatch(c->Character.isISOControl(c)||c>=0xD800&&c<=0xDFFF))throw new Invalid(Error.SCHEMA_INVALID);
        }
        return Map.copyOf(fields);
    }
    private static String decode(String text) {
        var bytes=new ByteArrayOutputStream();
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i);
            if(c=='%'){
                if(i+2>=text.length())throw new Invalid(Error.SCHEMA_INVALID);
                int a=Character.digit(text.charAt(++i),16),b=Character.digit(text.charAt(++i),16);
                if(a<0||b<0)throw new Invalid(Error.SCHEMA_INVALID);
                bytes.write(a*16+b);
            }else bytes.write(c=='+'?' ':c);
        }
        try{return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();}
        catch(CharacterCodingException e){throw new Invalid(Error.SCHEMA_INVALID);}
    }
    private static String form(String value){return URLEncoder.encode(value,StandardCharsets.UTF_8);}
    private static String pipe(Map<String,String> fields,List<String> order) {
        var values=new ArrayList<String>();
        for(String field:order){
            String value=fields.getOrDefault(field,"");
            if(value==null||value.indexOf('|')>=0||value.codePoints().anyMatch(Character::isISOControl))throw new Invalid(Error.SCHEMA_INVALID);
            values.add(value);
        }
        return String.join("|",values);
    }
    private static String required(Map<String,String> fields,String name,String pattern){String value=fields.get(name);if(value==null||!value.matches(pattern))throw new Invalid(Error.SCHEMA_INVALID);return value;}
    private static void optional(Map<String,String> fields,String name,String pattern){String value=fields.get(name);if(value!=null&&!value.isEmpty()&&!value.matches(pattern))throw new Invalid(Error.SCHEMA_INVALID);}
    private String sign(String text){return HexFormat.of().formatHex(hmac(secret,text));}
    private boolean verify(String text,String hash){
        if(hash==null||!hash.matches("[a-fA-F0-9]{128}"))return false;
        return MessageDigest.isEqual(hmac(secret,text),HexFormat.of().parseHex(hash));
    }
    static byte[] hmac(byte[] key,String text){
        try{var mac=Mac.getInstance("HmacSHA512");mac.init(new SecretKeySpec(key,"HmacSHA512"));return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));}
        catch(GeneralSecurityException e){throw new IllegalStateException("VNPAY_CRYPTO_UNAVAILABLE");}
    }
}
