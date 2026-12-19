package thesis.webplatform.cart;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

public final class CartInput {
    private CartInput() {}
    public record Add(String operationKey,String productId,long quantity) {
        public Add {uuid(operationKey);product(productId);positive(quantity);}
    }
    public record SetQuantity(long quantity,long expectedVersion) {
        public SetQuantity {positive(quantity);version(expectedVersion);}
    }
    public static Add add(JsonNode body) {
        object(body,3);
        if(!body.path("operation_key").isString()||!body.path("product_id").isString())throw invalid();
        return new Add(body.path("operation_key").asString(),body.path("product_id").asString(),number(body,"quantity"));
    }
    public static SetQuantity set(JsonNode body){object(body,2);return new SetQuantity(number(body,"quantity"),number(body,"expected_cart_version"));}
    public static long remove(JsonNode body){object(body,1);return version(number(body,"expected_cart_version"));}
    public static String product(String value){if(value==null||!value.matches("[A-Za-z0-9_-]{1,64}"))throw invalid();return value;}
    private static void uuid(String value){try{if(value==null||!UUID.fromString(value).toString().equals(value))throw invalid();}catch(IllegalArgumentException e){throw invalid();}}
    private static void object(JsonNode body,int size){if(body==null||!body.isObject()||body.size()!=size)throw invalid();}
    private static long number(JsonNode body,String name){var n=body.path(name);if(!n.isIntegralNumber()||!n.canConvertToLong())throw invalid();return n.asLong();}
    private static void positive(long value){if(value<=0)throw invalid();}
    private static long version(long value){if(value<0)throw invalid();return value;}
    static CartRequestException invalid(){return new CartRequestException(422,"INVALID_CART_INPUT","Số lượng phải là số nguyên dương; mã sản phẩm và phiên bản giỏ cần hợp lệ.");}
}
