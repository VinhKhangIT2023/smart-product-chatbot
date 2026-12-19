package thesis.webplatform.payment;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class VnpayPayRequestTest {
    private static final String REF="a".repeat(32),BASE="https://synthetic.ngrok-free.app",KEY="synthetic-not-merchant-secret";
    private final VnpayProtocol protocol=new VnpayProtocol("TEST0001",KEY);
    private final VnpayPayRequest requests=new VnpayPayRequest(protocol,"TEST0001",BASE);
    private PaymentTransitions.Payable attempt(String amount){return new PaymentTransitions.Payable(REF,amount,"20261009120000",LocalDateTime.of(2026,10,9,5,15));}
    private Map<String,String> fields(String url){
        var result=new HashMap<String,String>();for(String entry:URI.create(url).getRawQuery().split("&")){String[] parts=entry.split("=",2);result.put(URLDecoder.decode(parts[0],StandardCharsets.UTF_8),URLDecoder.decode(parts[1],StandardCharsets.UTF_8));}return result;
    }
    @Test void sandboxUrlUsesLockedAmountReferenceAndGmt7DeadlineWithoutRecipient(){
        String url=requests.url(attempt("50000"),"127.0.0.1");var fields=fields(url);
        assertThat(url).startsWith(VnpayPayRequest.PAY_URL+"?");assertThat(fields).containsEntry("vnp_Amount","5000000").containsEntry("vnp_TxnRef",REF).containsEntry("vnp_CreateDate","20261009120000").containsEntry("vnp_ExpireDate","20261009121500").containsEntry("vnp_CurrCode","VND").containsEntry("vnp_ReturnUrl",BASE+"/payments/vnpay/return").containsEntry("vnp_Locale","vn");
        assertThat(fields.get("vnp_OrderInfo")).isEqualTo("Thanh toan don demo "+REF);assertThat(fields.get("vnp_SecureHash")).isEqualTo(protocol.signPay(fields));assertThat(fields).hasSize(14);
    }
    @Test void maxWireAmountAndIpv6LiteralAreAccepted(){assertThat(fields(requests.url(attempt("9999999999"),"::1"))).containsEntry("vnp_Amount","999999999900").containsEntry("vnp_IpAddr","::1");}
    @Test void localDemoSignsTheExactLoopbackReturn(){
        var local=new VnpayPayRequest(protocol,"TEST0001",BASE,true);
        var fields=fields(local.url(attempt("50000"),"127.0.0.1"));
        assertThat(fields).containsEntry("vnp_ReturnUrl","http://127.0.0.1:8080/payments/vnpay/return");
        assertThat(fields.get("vnp_SecureHash")).isEqualTo(protocol.signPay(fields));
    }
    @Test void invalidAmountDateReferenceAndIpNeverGenerateRedirect(){
        for(String amount:List.of("0","-1","1.1","10000000000","NaN"))assertThatThrownBy(()->requests.url(attempt(amount),"127.0.0.1")).hasMessage("VNPAY_PAY_REQUEST_INVALID");
        for(String ip:List.of("example.com","127.0.0.1\r\nX:X","256.0.0.1","::::","1.2.3.4&x=y"))assertThatThrownBy(()->requests.url(attempt("1"),ip)).hasMessage("VNPAY_PAY_REQUEST_INVALID");
        assertThatThrownBy(()->requests.url(new PaymentTransitions.Payable(REF,"1","20260230120000",LocalDateTime.now()),"127.0.0.1")).hasMessage("VNPAY_PAY_REQUEST_INVALID");
        assertThatThrownBy(()->requests.url(new PaymentTransitions.Payable("bad","1","20261009120000",LocalDateTime.now()),"127.0.0.1")).hasMessage("VNPAY_PAY_REQUEST_INVALID");
        assertThatThrownBy(()->requests.url(new PaymentTransitions.Payable(REF,"1","20261009120000",LocalDateTime.of(2026,10,9,5,0)),"127.0.0.1")).hasMessage("VNPAY_PAY_REQUEST_INVALID");
    }
    @Test void callbackBaseMustMatchChosenHttpsDevDomainAndNoSecretsInDiagnostics(){
        for(String base:List.of("http://synthetic.ngrok-free.app","https://synthetic.ngrok-free.app/x","https://user@synthetic.ngrok-free.app","https://synthetic.ngrok-free.app?x=1","https://example.com"))assertThatThrownBy(()->new VnpayPayRequest(protocol,"TEST0001",base)).hasMessage("VNPAY_CONFIG_INVALID");
        assertThat(requests.toString()).doesNotContain(KEY,BASE,"TEST0001");assertThat(attempt("1").toString()).doesNotContain(REF);
    }
}
