package thesis.webplatform.account;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class AccountInputsTest {
    @Test void passwordCountsUnicodeCodePointsAndPreservesSpaces() {
        for (String value : new String[]{"a".repeat(8),"a".repeat(128),"🍚".repeat(8),"🍚".repeat(128)," 123456 "}) {
            assertThatCode(() -> AccountInputs.password(value,value)).doesNotThrowAnyException();
        }
        for (String value : new String[]{"a".repeat(7),"a".repeat(129),"🍚".repeat(7),"🍚".repeat(129)}) {
            assertThatThrownBy(() -> AccountInputs.password(value,value)).isInstanceOf(AccountInputException.class);
        }
        assertThatThrownBy(() -> AccountInputs.password(" 123456 ","123456")).isInstanceOf(AccountInputException.class);
        assertThatThrownBy(() -> AccountInputs.password(null,null)).isInstanceOf(AccountInputException.class);
    }

    @Test void emailIsAsciiNormalizedAndDeliveryCaseIsPreserved() {
        try (var factory=Validation.buildDefaultValidatorFactory()) {
            var input=AccountInputs.registration(factory.getValidator(),"  Test@Example.invalid  ","  Bạn đọc 🍚  ","12345678","12345678");
            assertThat(input.login()).isEqualTo("test@example.invalid");
            assertThat(input.delivery()).isEqualTo("Test@Example.invalid");
            assertThat(input.displayName()).isEqualTo("Bạn đọc 🍚");
            for (String email : new String[]{"", "không@example.invalid", "not-an-email", "a".repeat(255)+"@example.invalid"}) {
                assertThatThrownBy(() -> AccountInputs.registration(factory.getValidator(),email,"Tên","12345678","12345678"))
                        .isInstanceOf(AccountInputException.class);
            }
            assertThatThrownBy(() -> AccountInputs.registration(factory.getValidator(),"test@example.invalid","🍚".repeat(121),"12345678","12345678"))
                    .isInstanceOf(AccountInputException.class);
            assertThatCode(() -> AccountInputs.registration(factory.getValidator(),"test@example.invalid","🍚".repeat(120),"12345678","12345678"))
                    .doesNotThrowAnyException();
        }
    }
}
