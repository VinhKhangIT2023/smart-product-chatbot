package thesis.webplatform.payment;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.time.*;
import java.time.format.*;
import java.util.*;

/** Sandbox redirect generation only; no provider HTTP, database or status authority. */
public final class VnpayPayRequest {
    public static final String PAY_URL="https://sandbox.vnpayment.vn/paymentv2/vpcpay.html";
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);
    private final VnpayProtocol protocol;
    private final String terminal,returnUrl;
    public VnpayPayRequest(VnpayProtocol protocol,String terminal,String base){
        this(protocol,terminal,base,false);
    }
    VnpayPayRequest(VnpayProtocol protocol,String terminal,String base,boolean localReturn){
        if(protocol==null||terminal==null||!terminal.matches("[A-Za-z0-9]{8}")||base==null||!base.matches("https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.ngrok-free\\.(?:app|dev|pizza)"))throw new IllegalArgumentException("VNPAY_CONFIG_INVALID");
        this.protocol=protocol;this.terminal=terminal;
        this.returnUrl=(localReturn?"http://127.0.0.1:8080":base)+"/payments/vnpay/return";
    }
    public String url(PaymentTransitions.Payable attempt,String ip){
        if(attempt==null||!attempt.reference().matches("[a-z0-9]{32}"))throw invalid();
        String amount;
        try{
            var vnd=new BigDecimal(attempt.amountVnd());if(vnd.signum()<=0||vnd.scale()!=0)throw invalid();
            amount=vnd.multiply(new BigDecimal("100")).toBigIntegerExact().toString();if(amount.length()>12)throw invalid();
            var created=LocalDateTime.parse(attempt.createdGmt7(),DATE).toInstant(ZoneOffset.ofHours(7));
            if(attempt.expiresUtc()==null||!attempt.expiresUtc().toInstant(ZoneOffset.UTC).isAfter(created))throw invalid();
        }catch(RuntimeException error){throw invalid();}
        if(!literalIp(ip))throw invalid();
        var fields=new TreeMap<String,String>();
        fields.put("vnp_Version","2.1.0");fields.put("vnp_Command","pay");fields.put("vnp_TmnCode",terminal);
        fields.put("vnp_Amount",amount);fields.put("vnp_CurrCode","VND");fields.put("vnp_TxnRef",attempt.reference());
        fields.put("vnp_OrderInfo","Thanh toan don demo "+attempt.reference());fields.put("vnp_OrderType","other");
        fields.put("vnp_Locale","vn");fields.put("vnp_ReturnUrl",returnUrl);fields.put("vnp_IpAddr",ip);
        fields.put("vnp_CreateDate",attempt.createdGmt7());fields.put("vnp_ExpireDate",attempt.expiresUtc().toInstant(ZoneOffset.UTC).atOffset(ZoneOffset.ofHours(7)).format(DATE));
        return PAY_URL+"?"+VnpayProtocol.payCanonical(fields)+"&vnp_SecureHash="+protocol.signPay(fields);
    }
    private static boolean literalIp(String ip){
        if(ip==null||ip.length()>45)return false;
        if(ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))return Arrays.stream(ip.split("\\.")).allMatch(part->Integer.parseInt(part)<=255);
        // A colon and only hexadecimal/colon characters force literal IPv6 parsing, never hostname DNS.
        if(!ip.contains(":")||!ip.matches("[0-9a-fA-F:]+"))return false;
        try{return InetAddress.getByName(ip).getAddress().length==16;}catch(Exception error){return false;}
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("VNPAY_PAY_REQUEST_INVALID");}
    @Override public String toString(){return "VnpayPayRequest[redacted]";}
}
