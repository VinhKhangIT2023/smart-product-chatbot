package thesis.webplatform.payment;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class VnpayQueryResponseParserTest {
    static final String REF="a".repeat(32),TERMINAL="TEST0001",SECRET="synthetic-not-merchant-secret";
    final VnpayProtocol protocol=new VnpayProtocol(TERMINAL,SECRET);
    final VnpayQueryResponseParser parser=new VnpayQueryResponseParser(protocol,TERMINAL);
    static Map<String,String> fields(){var m=new LinkedHashMap<String,String>();m.put("vnp_ResponseId","providerGenerated42");m.put("vnp_Command","querydr");m.put("vnp_ResponseCode","00");m.put("vnp_Message","Transaction found");m.put("vnp_TmnCode",TERMINAL);m.put("vnp_TxnRef",REF);m.put("vnp_Amount","5000000");m.put("vnp_BankCode","NCB");m.put("vnp_PayDate","20261009120000");m.put("vnp_TransactionNo","123456789");m.put("vnp_TransactionType","01");m.put("vnp_TransactionStatus","00");m.put("vnp_OrderInfo","Synthetic query");return m;}
    byte[] signed(Map<String,String> fields){
        var all=new LinkedHashMap<>(fields);
        // Test helper signs the provider's documented pipe order; no HTTP or runtime merchant.
        List<String> order=List.of("vnp_ResponseId","vnp_Command","vnp_ResponseCode","vnp_Message","vnp_TmnCode","vnp_TxnRef","vnp_Amount","vnp_BankCode","vnp_PayDate","vnp_TransactionNo","vnp_TransactionType","vnp_TransactionStatus","vnp_OrderInfo","vnp_PromotionCode","vnp_PromotionAmount");
        String data=String.join("|",order.stream().map(k->fields.getOrDefault(k,"")).toList());
        try{var mac=javax.crypto.Mac.getInstance("HmacSHA512");mac.init(new javax.crypto.spec.SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8),"HmacSHA512"));all.put("vnp_SecureHash",HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8))));}catch(Exception e){throw new IllegalStateException(e);}
        return new JsonMapper().writeValueAsString(all).getBytes(StandardCharsets.UTF_8);
    }
    @Test void authenticatedPaymentAndFailureStatusComeFromQueryTransactionStatus(){
        var success=parser.parse(signed(fields()),REF,"50000");assertThat(success.notification().successful()).isTrue();assertThat(success.notification().paidAt()).isEqualTo(Instant.parse("2026-10-09T05:00:00Z"));
        var failure=fields();failure.put("vnp_TransactionStatus","02");var result=parser.parse(signed(failure),REF,"50000");assertThat(result.notification().successful()).isFalse();assertThat(result.notification().transactionStatus()).isEqualTo("02");
        assertThat(result.toString()).doesNotContain(REF,SECRET);
    }
    @Test void signedQueryErrorDoesNotProvePaymentEvenWhenStatusIs00(){var m=fields();m.put("vnp_ResponseCode","91");var result=parser.parse(signed(m),REF,"50000");assertThat(result.responseCode()).isEqualTo("91");assertThat(result.notification()).isNull();}
    @Test void signatureReferenceTerminalAmountAndRefundTypeMustMatch(){
        var m=fields();m.put("vnp_TxnRef","b".repeat(32));assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_CORRELATION_INVALID");
        m.put("vnp_TxnRef",REF);m.put("vnp_TmnCode","OTHER001");assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_CORRELATION_INVALID");
        m.put("vnp_TmnCode",TERMINAL);m.put("vnp_Amount","1");assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_AMOUNT_INVALID");
        m.put("vnp_Amount","5000000");m.put("vnp_TransactionType","02");assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_TYPE_UNSUPPORTED");
        var corrupt=new String(signed(fields()),StandardCharsets.UTF_8).replace("Transaction found","Tampered response");assertThatThrownBy(()->parser.parse(corrupt.getBytes(StandardCharsets.UTF_8),REF,"50000")).hasMessage("VNPAY_QUERY_SIGNATURE_INVALID");
    }
    @Test void strictJsonUtf8SizeDuplicatesUnknownFieldsAndTextLimits(){
        for(String text:List.of("{} {}","{\"vnp_Amount\":\"1\",\"vnp_Amount\":\"2\"}","{\"vnp_Amount\":1}","{\"unknown\":\"data\"}","{\"vnp_Message\":\"x|y\"}","{\"vnp_Message\":\"x\\n\"}"))assertThatThrownBy(()->parser.parse(text.getBytes(StandardCharsets.UTF_8),REF,"50000")).hasMessage("VNPAY_QUERY_RESPONSE_INVALID");
        assertThatThrownBy(()->parser.parse(new byte[]{(byte)0xc3,0x28},REF,"50000")).hasMessage("VNPAY_QUERY_RESPONSE_INVALID");assertThatThrownBy(()->parser.parse(new byte[VnpayQueryResponseParser.MAX_BYTES+1],REF,"50000")).hasMessage("VNPAY_QUERY_SIZE_INVALID");
        var m=fields();m.put("vnp_Message","x".repeat(257));assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_RESPONSE_INVALID");
    }
    @Test void optionalEmptyFieldsAndProviderResponseIdDoNotRequireRequestIdEcho(){
        var m=fields();m.remove("vnp_Command");m.remove("vnp_PayDate");m.put("vnp_PromotionCode","");m.put("vnp_PromotionAmount","");
        var result=parser.parse(signed(m),REF,"50000");assertThat(result.notification().successful()).isTrue();assertThat(result.notification().paidAt()).isNull();
    }
    @Test void malformedPaidDateAndUnknownStatusCannotApply(){var m=fields();m.put("vnp_PayDate","20260230120000");assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_RESPONSE_INVALID");m.put("vnp_PayDate","");m.put("vnp_TransactionStatus","03");assertThatThrownBy(()->parser.parse(signed(m),REF,"50000")).hasMessage("VNPAY_QUERY_STATUS_UNSUPPORTED");}
}
