package thesis.webplatform.payment;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class VnpayProtocolTest {
    final VnpayProtocol protocol=new VnpayProtocol("TEST0001","synthetic-key-only-123");
    Map<String,String> notification(){
        var fields=new HashMap<String,String>();
        fields.put("vnp_TmnCode","TEST0001");fields.put("vnp_Amount","2500000");fields.put("vnp_TxnRef","a".repeat(32));
        fields.put("vnp_ResponseCode","00");fields.put("vnp_TransactionStatus","00");fields.put("vnp_TransactionNo","123");
        fields.put("vnp_OrderInfo","Thanh toan don "+"a".repeat(32));fields.put("vnp_BankCode","NCB");fields.put("vnp_PayDate","20261009181500");
        return fields;
    }
    String query(Map<String,String> fields){return VnpayProtocol.payCanonical(fields)+"&vnp_SecureHash="+protocol.signPay(fields);}
    @Test void rfc4231KnownHmacSha512Vector(){
        byte[] key=new byte[20];Arrays.fill(key,(byte)0x0b);
        assertThat(HexFormat.of().formatHex(VnpayProtocol.hmac(key,"Hi There"))).isEqualTo("87aa7cdea5ef619d4ff0b4241a1d6cb02379f4e2ce4ec2787ad0b30545e17cde"+"daa833b7d6b8a702038b274eaea3f4e4be9d914eeb61f1702e696c203a126854");
    }
    @Test void paySortFormEncodingAndIndependentPythonGolden(){
        var fields=new LinkedHashMap<String,String>();fields.put("vnp_TmnCode","TEST0001");fields.put("vnp_OrderInfo","A B+C&D");fields.put("vnp_Amount","2500000");fields.put("empty","");fields.put("vnp_SecureHash","excluded");fields.put("vnp_SecureHashType","excluded");
        assertThat(VnpayProtocol.payCanonical(fields)).isEqualTo("vnp_Amount=2500000&vnp_OrderInfo=A+B%2BC%26D&vnp_TmnCode=TEST0001");
        assertThat(protocol.signPay(fields)).isEqualTo("86786ae54415284f6e51b96e21d2fd24f2f7d443bb0ff275cf27a8749c30cc155c7aa0b669e9cec833255aee00f9db33367b8fea33cce64366df812d26ca423e");
        assertThat(VnpayProtocol.payCanonical(Map.of("vnp_OrderInfo","Đồ bếp 🍚"))).isEqualTo("vnp_OrderInfo=%C4%90%E1%BB%93+b%E1%BA%BFp+%F0%9F%8D%9A");
    }
    @Test void signedNotificationGmtSevenAndBothSuccessFields(){
        var fields=notification();var result=protocol.notification(query(fields));
        assertThat(result.successful()).isTrue();assertThat(result.paidAt()).isEqualTo(Instant.parse("2026-10-09T11:15:00Z"));
        assertThat(result.wireAmount()).isEqualTo("2500000");assertThat(result.toString()).doesNotContain(result.reference(),result.wireAmount());
        fields.put("vnp_TransactionStatus","01");assertThat(protocol.notification(query(fields)).successful()).isFalse();
        fields.put("vnp_TransactionStatus","00");fields.put("vnp_ResponseCode","24");assertThat(protocol.notification(query(fields)).successful()).isFalse();
    }
    @Test void tamperBadHashAndOtherTerminalAreRejectedBeforeBusiness(){
        var fields=notification();String signed=query(fields);
        for(String bad:new String[]{signed.replace("vnp_Amount=2500000","vnp_Amount=2500100"),signed.replaceFirst("vnp_SecureHash=[a-f0-9]{128}","vnp_SecureHash="+"0".repeat(128)),signed.replaceFirst("vnp_SecureHash=[a-f0-9]{128}","vnp_SecureHash=abc")})
            assertThatThrownBy(()->protocol.notification(bad)).isInstanceOf(VnpayProtocol.Invalid.class).hasMessage("SIGNATURE_INVALID");
        fields.put("vnp_TmnCode","OTHER001");assertThatThrownBy(()->protocol.notification(query(fields))).hasMessage("TERMINAL_MISMATCH");
        String upper=signed.substring(0,signed.indexOf("vnp_SecureHash="))+"vnp_SecureHash="+protocol.signPay(notification()).toUpperCase(Locale.ROOT);
        assertThat(protocol.notification(upper).successful()).isTrue();
    }
    @Test void duplicateDecodedNamesInvalidUtf8AndControlsAreRejected(){
        String signed=query(notification());
        for(String bad:new String[]{signed+"&vnp_Amount=2500000",signed+"&%76np_Amount=2500000",signed+"&unknown=x",signed+"&",signed.replace("vnp_BankCode=NCB","vnp_BankCode=%C0%AF"),signed.replace("vnp_BankCode=NCB","vnp_BankCode=%GG"),signed.replace("vnp_BankCode=NCB","vnp_BankCode=%00"),signed.replace("vnp_BankCode=NCB","vnp_BankCode=%ED%A0%80"),"x".repeat(4097)})
            assertThatThrownBy(()->protocol.notification(bad)).isInstanceOf(VnpayProtocol.Invalid.class).hasMessage("SCHEMA_INVALID");
    }
    @Test void signedWrongSchemaNeverReturnsNotification(){
        for(String[] edit:new String[][]{{"vnp_PayDate","20260230180000"},{"vnp_PayDate","20261009000060"},{"vnp_Amount","2500000000000"},{"vnp_ResponseCode","0"},{"vnp_TransactionStatus","paid"},{"vnp_TransactionNo","abc"},{"vnp_TxnRef","ref/other"},{"vnp_SecureHashType","MD5"}}){
            var fields=notification();fields.put(edit[0],edit[1]);String signed=query(fields);
            if(edit[0].equals("vnp_SecureHashType"))signed+="&vnp_SecureHashType=MD5";
            String input=signed;assertThatThrownBy(()->protocol.notification(input)).hasMessage("SCHEMA_INVALID");
        }
    }
    @Test void encodedPlusEmptyOptionalAndMissingDateAreHandledExactly(){
        var fields=notification();fields.put("vnp_OrderInfo","A B+C&D");fields.remove("vnp_PayDate");fields.put("vnp_BankTranNo","");
        var result=protocol.notification(query(fields));assertThat(result.paidAt()).isNull();
        String escaped=query(fields).replace("A+B%2BC%26D","A%20B%2bC%26D");assertThat(protocol.notification(escaped).successful()).isTrue();
        fields.remove("vnp_TransactionNo");assertThatThrownBy(()->protocol.notification(query(fields))).hasMessage("SCHEMA_INVALID");
    }
    @Test void queryDrPipeOrderAndOptionalEmptyPositionsUseDifferentAlgorithm(){
        var fields=Map.of("vnp_RequestId","abc","vnp_Version","2.1.0","vnp_Command","querydr","vnp_TmnCode","TEST0001","vnp_TxnRef","ref","vnp_TransactionDate","20261009180000","vnp_CreateDate","20261009180100","vnp_IpAddr","127.0.0.1","vnp_OrderInfo","Query ref");
        assertThat(protocol.signQueryRequest(fields)).isEqualTo("68e926b53bc08a148455641e29f4b26c10535a5c0f0d90d7fd8d083596f75ee1e853d42347848211140d67a160b8d41c250c18ff23886a8ea984f503321068df");
        assertThat(protocol.signPay(fields)).isNotEqualTo(protocol.signQueryRequest(fields));
        var response=new HashMap<String,String>(Map.of("vnp_ResponseId","resp","vnp_Command","querydr","vnp_ResponseCode","00","vnp_Message","Success","vnp_TmnCode","TEST0001","vnp_TxnRef","ref","vnp_Amount","2500000","vnp_BankCode","NCB","vnp_TransactionNo","123","vnp_TransactionType","01"));
        response.put("vnp_TransactionStatus","00");response.put("vnp_OrderInfo","Query ref");response.put("vnp_SecureHash","4a1d2a6fd5a720023c8f909b07a07c53991a54c4327f6150b1ef5afc86a5b962f9f2632efa59c7cd4f5061ad182d03880acbf9db13b3778ed63c2cc8f4036ff8");
        assertThat(protocol.verifyQueryResponse(response)).isTrue();response.put("vnp_Amount","2500100");assertThat(protocol.verifyQueryResponse(response)).isFalse();
        assertThatThrownBy(()->protocol.signQueryRequest(Map.of("vnp_OrderInfo","A|B"))).hasMessage("SCHEMA_INVALID");
    }
    @Test void configAndDiagnosticsDoNotExposeSecrets(){
        assertThat(protocol.toString()).doesNotContain("TEST0001","synthetic-key-only-123");
        for(String key:new String[]{null,"","short","with whitespace value","with\ncontrolvalue"})assertThatThrownBy(()->new VnpayProtocol("TEST0001",key)).hasMessage("VNPAY_CONFIG_INVALID");
        assertThatThrownBy(()->new VnpayProtocol("WRONG", "synthetic-key-only-123")).hasMessage("VNPAY_CONFIG_INVALID");
    }
}
