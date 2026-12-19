package thesis.webplatform.checkout;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import thesis.webplatform.pricing.FxException;
import static org.assertj.core.api.Assertions.*;

class CheckoutInputMoneyTest {
    final String key="abcdef01-2345-4678-9234-abcdef012345",quote="abcdef01-2345-4678-9234-abcdef012346";
    final ObjectMapper json=new ObjectMapper();
    @Test void unicodeBoundsAndRecipientNormalizationDoNotExposeData(){
        var input=new CheckoutInput(key,9007199254740993L,quote," \u00a0"+"🍚".repeat(120)+" "," +84 (90) 000-0000 ","🍚".repeat(1000));
        assertThat(input.recipientName()).hasSize(240);assertThat(input.recipientPhone()).isEqualTo("+84 (90) 000-0000");assertThat(input.toString()).doesNotContain(input.recipientName(),input.recipientPhone(),input.recipientAddress(),key,quote);
        assertThatThrownBy(()->new CheckoutInput(key,0,quote,"🍚".repeat(121),"0900000000","Demo")).isInstanceOf(CheckoutRequestException.class);
        assertThatThrownBy(()->new CheckoutInput(key,0,quote,"Demo","0900000000","🍚".repeat(1001))).isInstanceOf(CheckoutRequestException.class);
    }
    @Test void blankControlSurrogateAndInvalidPhoneCannotBecomeOrderInput(){
        for(String name:new String[]{null,""," \u00a0 ","demo\0","demo\n","\ud800","\udc00"})assertThatThrownBy(()->new CheckoutInput(key,0,quote,name,"0900000000","Demo")).isInstanceOf(CheckoutRequestException.class);
        for(String phone:new String[]{null,"abc","+++","1".repeat(33),"090\n0000"})assertThatThrownBy(()->new CheckoutInput(key,0,quote,"Demo",phone,"Demo")).isInstanceOf(CheckoutRequestException.class);
    }
    @Test void onlyOwnerFreeCheckoutFieldsAndExactIntegerVersionsAreAccepted(){
        var input=json.createObjectNode().put("checkout_key",key).put("quote_id",quote).put("cart_version",Long.MAX_VALUE).put("recipient_name","Synthetic").put("recipient_phone","0900000000").put("recipient_address","Synthetic address");
        assertThat(CheckoutInput.from(input).cartVersion()).isEqualTo(Long.MAX_VALUE);
        for(String extra:new String[]{"account_id","price","amount_vnd","stock","fx_snapshot_id"})assertThatThrownBy(()->CheckoutInput.from(input.deepCopy().put(extra,"client-controlled"))).isInstanceOf(CheckoutRequestException.class);
        for(String number:new String[]{"-1","1.0","\"1\"","9223372036854775808","null"})assertThatThrownBy(()->CheckoutInput.preview(json.readTree("{\"cart_version\":"+number+"}"))).isInstanceOf(CheckoutRequestException.class);
        assertThatThrownBy(()->new CheckoutInput(key.toUpperCase(),0,quote,"Demo","1","Demo")).isInstanceOf(CheckoutRequestException.class);
    }
    @Test void providerAmountBoundaryIsIndependentOfStorageCapacity(){
        assertThat(CheckoutMoney.wireAmount(new BigDecimal("9999999999"))).isEqualTo("999999999900");
        assertThat(CheckoutMoney.wireAmount(BigDecimal.ONE)).isEqualTo("100");
        for(BigDecimal n:new BigDecimal[]{new BigDecimal("10000000000"),new BigDecimal("1.5"),BigDecimal.ZERO,new BigDecimal("-1")})assertThatThrownBy(()->CheckoutMoney.wireAmount(n)).isInstanceOf(CheckoutRequestException.class);
        assertThatThrownBy(()->CheckoutMoney.total(List.of(new BigDecimal("5000000000"),new BigDecimal("5000000000")))).isInstanceOf(CheckoutRequestException.class);
    }
    @Test void lineAndSumUseExactIntegersWithoutLongOverflowOrSilentRounding(){
        assertThat(CheckoutMoney.line(new BigDecimal("25001"),3)).isEqualByComparingTo("75003");
        assertThat(CheckoutMoney.total(List.of(new BigDecimal("75003"),new BigDecimal("2")))).isEqualByComparingTo("75005");
        assertThat(CheckoutMoney.line(BigDecimal.ONE,Long.MAX_VALUE)).isEqualByComparingTo(Long.toString(Long.MAX_VALUE));
        assertThatThrownBy(()->CheckoutMoney.line(new BigDecimal("0.5"),3)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->CheckoutMoney.line(new BigDecimal("99999999999999999999"),Long.MAX_VALUE)).isInstanceOf(FxException.class);
    }
}
