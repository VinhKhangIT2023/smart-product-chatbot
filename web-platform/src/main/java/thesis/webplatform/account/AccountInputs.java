package thesis.webplatform.account;

import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class AccountInputs {
    private AccountInputs() {}
    private record Address(@NotBlank @Email @Size(max=254) String value) {}
    public record Registration(String login, String delivery, String displayName) {}

    public static Registration registration(Validator validator, String email, String name,
                                            String password, String confirmation) {
        Map<String,String> errors = new LinkedHashMap<>();
        String delivery = email == null ? "" : email.trim();
        if (!delivery.chars().allMatch(c -> c < 128) || !validator.validate(new Address(delivery)).isEmpty()) {
            errors.put("email", "Email chưa hợp lệ hoặc vượt quá 254 ký tự.");
        }
        String display = name == null ? "" : name.strip();
        if (display.isBlank() || display.codePointCount(0,display.length()) > 120) {
            errors.put("display_name", "Tên hiển thị cần có từ 1 đến 120 ký tự.");
        }
        passwordErrors(password, confirmation, errors);
        if (!errors.isEmpty()) throw new AccountInputException(errors);
        return new Registration(delivery.toLowerCase(Locale.ROOT), delivery, display);
    }

    public static void password(String password, String confirmation) {
        Map<String,String> errors = new LinkedHashMap<>();
        passwordErrors(password, confirmation, errors);
        if (!errors.isEmpty()) throw new AccountInputException(errors);
    }

    private static void passwordErrors(String password, String confirmation, Map<String,String> errors) {
        int count = password == null ? 0 : password.codePointCount(0,password.length());
        if (count < 8 || count > 128) errors.put("password", "Mật khẩu cần có từ 8 đến 128 ký tự.");
        if (password == null || !password.equals(confirmation)) errors.put("confirmation", "Mật khẩu xác nhận chưa khớp.");
    }

    public static String loginKey(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    public static String emailKey(Validator validator,String email) {
        String delivery=email==null ? "" : email.trim();
        if (!delivery.chars().allMatch(c->c<128) || !validator.validate(new Address(delivery)).isEmpty()) {
            throw new AccountInputException(Map.of("email","Email chưa hợp lệ hoặc vượt quá 254 ký tự."));
        }
        return delivery.toLowerCase(Locale.ROOT);
    }
}
