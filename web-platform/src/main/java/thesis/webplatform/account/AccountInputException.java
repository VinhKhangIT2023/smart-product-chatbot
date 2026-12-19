package thesis.webplatform.account;

import java.util.Map;

public class AccountInputException extends RuntimeException {
    private final Map<String,String> fields;
    public AccountInputException(Map<String,String> fields) {
        super("Thông tin tài khoản chưa hợp lệ.");
        this.fields = Map.copyOf(fields);
    }
    public Map<String,String> fields() { return fields; }
}
