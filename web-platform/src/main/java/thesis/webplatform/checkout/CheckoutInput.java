package thesis.webplatform.checkout;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Validated browser fields only; does not persist recipient or accept client prices/owner. */
public record CheckoutInput(String checkoutKey,long cartVersion,String quoteId,String recipientName,String recipientPhone,String recipientAddress) {
    public CheckoutInput {
        uuid(checkoutKey);uuid(quoteId);version(cartVersion);
        recipientName=text(recipientName,120);recipientPhone=text(recipientPhone,32);recipientAddress=text(recipientAddress,1000);
        if(!recipientPhone.matches("[0-9+(). -]{1,32}")||!recipientPhone.matches(".*[0-9].*"))throw invalid();
    }
    public static CheckoutInput from(JsonNode body) {
        object(body,6);
        return new CheckoutInput(string(body,"checkout_key"),number(body,"cart_version"),string(body,"quote_id"),string(body,"recipient_name"),string(body,"recipient_phone"),string(body,"recipient_address"));
    }
    public static long preview(JsonNode body){object(body,1);return version(number(body,"cart_version"));}
    private static void object(JsonNode body,int size){if(body==null||!body.isObject()||body.size()!=size)throw invalid();}
    private static String string(JsonNode body,String name){var n=body.path(name);if(!n.isString())throw invalid();return n.asString();}
    private static long number(JsonNode body,String name){var n=body.path(name);if(!n.isIntegralNumber()||!n.canConvertToLong())throw invalid();return n.asLong();}
    private static long version(long value){if(value<0)throw invalid();return value;}
    private static void uuid(String value){try{if(value==null||!UUID.fromString(value).toString().equals(value))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    private static String text(String value,int max){
        if(value==null)throw invalid();
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);if(Character.isISOControl(c)||Character.isLowSurrogate(c))throw invalid();
            if(Character.isHighSurrogate(c)&&(i+1>=value.length()||!Character.isLowSurrogate(value.charAt(++i))))throw invalid();
        }
        int start=0,end=value.length();
        while(start<end&&space(value.codePointAt(start)))start+=Character.charCount(value.codePointAt(start));
        while(end>start&&space(value.codePointBefore(end)))end-=Character.charCount(value.codePointBefore(end));
        String result=value.substring(start,end);int length=result.codePointCount(0,result.length());
        if(length<1||length>max)throw invalid();return result;
    }
    private static boolean space(int cp){return Character.isWhitespace(cp)||Character.isSpaceChar(cp);}
    private static CheckoutRequestException invalid(){return new CheckoutRequestException(422,"INVALID_CHECKOUT_INPUT","Cần mã xác nhận và phiên bản giỏ hợp lệ, tên/điện thoại/địa chỉ nhận hàng demo đúng giới hạn.");}
    @Override public String toString(){return "CheckoutInput[redacted]";}
}
