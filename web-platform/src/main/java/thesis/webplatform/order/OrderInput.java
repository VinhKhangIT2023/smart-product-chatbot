package thesis.webplatform.order;

import java.util.UUID;
import tools.jackson.databind.JsonNode;
import thesis.webplatform.checkout.CheckoutRequestException;

public final class OrderInput {
    private OrderInput() {}
    public static String uuid(String value) {
        try {
            if (value == null || !UUID.fromString(value).toString().equals(value)) throw invalid();
            return value;
        } catch (IllegalArgumentException error) { throw invalid(); }
    }
    public static String reAdd(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.path("operation_key").isString()) throw invalid();
        return uuid(body.path("operation_key").asString());
    }
    public static void cancel(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 0) throw invalid();
    }
    public static void page(int page,int size) {
        if (page < 0 || size < 1 || size > 100) throw invalid();
    }
    public static CheckoutRequestException invalid() {
        return new CheckoutRequestException(422,"INVALID_ORDER_INPUT","Cần mã đơn, mã thao tác và bộ lọc hợp lệ.");
    }
}
