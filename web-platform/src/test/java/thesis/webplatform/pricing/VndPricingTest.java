package thesis.webplatform.pricing;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class VndPricingTest {
    static final Instant NOW=Instant.parse("2026-10-08T12:00:00Z");
    @Test void halfUpUnitBeforeQuantityAndFixedIndependentOfExpiredOrMissingFx() {
        var unit=VndPricing.unitPrice(VndPricing.Mode.USD_DERIVED,new BigDecimal("1.005"),null,new BigDecimal("100"),NOW,NOW);
        assertThat(unit).isEqualByComparingTo("101");
        assertThat(VndPricing.lineTotal(unit,3)).isEqualByComparingTo("303"); // Rounding the line instead would be302.
        assertThat(VndPricing.unitPrice(VndPricing.Mode.FIXED_VND,null,new BigDecimal("500"),null,null,NOW)).isEqualByComparingTo("500");
        assertThat(VndPricing.unitPrice(VndPricing.Mode.FIXED_VND,null,new BigDecimal("500"),new BigDecimal("1"),NOW.minusSeconds(72*3600+1),NOW)).isEqualByComparingTo("500");
    }
    @Test void sourceAgeExact72HoursFutureMissingAndOverflowAreNotSilentlyCapped() {
        assertThat(VndPricing.age(NOW.minusSeconds(72*3600),NOW)).isEqualTo(VndPricing.FxAge.STALE);
        assertThat(VndPricing.age(NOW.minusSeconds(72*3600+1),NOW)).isEqualTo(VndPricing.FxAge.UNAVAILABLE);
        assertThat(VndPricing.age(NOW.minusSeconds(24*3600),NOW)).isEqualTo(VndPricing.FxAge.CURRENT);
        assertThat(VndPricing.age(NOW.plusSeconds(1),NOW)).isEqualTo(VndPricing.FxAge.UNAVAILABLE);
        assertThatThrownBy(()->VndPricing.unitPrice(VndPricing.Mode.USD_DERIVED,BigDecimal.ONE,null,BigDecimal.ONE,null,NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->VndPricing.unitPrice(VndPricing.Mode.FIXED_VND,null,new BigDecimal("0.5"),null,null,NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->VndPricing.unitPrice(VndPricing.Mode.USD_DERIVED,new BigDecimal("0.001"),null,BigDecimal.ONE,NOW,NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->VndPricing.lineTotal(new BigDecimal("99999999999999999999"),2)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->VndPricing.lineTotal(BigDecimal.ONE,0)).isInstanceOf(FxException.class);
    }
    static byte[] response(String rate,long last,long next) {
        return ("{\"result\":\"success\",\"provider\":\"https://www.exchangerate-api.com\",\"base_code\":\"USD\",\"time_last_update_unix\":"+last+",\"time_next_update_unix\":"+next+",\"time_eol_unix\":0,\"rates\":{\"VND\":"+rate+"}}").getBytes(StandardCharsets.UTF_8);
    }
    @Test void providerDecimalIsExactAndProvenanceUsesSourceTimeNotFetch() {
        var parser=new FxResponseParser();
        var fetched=parser.parse(response("25400.123456789123",NOW.minusSeconds(3600).getEpochSecond(),NOW.plusSeconds(23*3600).getEpochSecond()),NOW);
        assertThat(fetched.rate()).isEqualByComparingTo("25400.123456789123");
        assertThat(fetched.sourceUpdatedAt()).isEqualTo(NOW.minusSeconds(3600)); assertThat(fetched.fetchedAt()).isEqualTo(NOW);
        assertThat(fetched.responseHash()).matches("[0-9a-f]{64}");
    }
    @Test void malformedDuplicateTruncatedNonUsdFutureExpiredAndPrecisionFailWithoutRawProviderPayload() {
        var parser=new FxResponseParser(); long now=NOW.getEpochSecond();
        for(String rate:new String[]{"0","-1","\"25400\"","25400.1234567891234","1e999"})
            assertThatThrownBy(()->parser.parse(response(rate,now,now+86400),NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->parser.parse(response("25400",now+1,now+86400),NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->parser.parse(response("25400",now-72*3600-1,now+86400),NOW)).isInstanceOf(FxException.class);
        String valid=new String(response("25400",now,now+86400),StandardCharsets.UTF_8);
        for(String bad:new String[]{valid+"{}",valid.replace("\"base_code\":\"USD\"","\"base_code\":\"USD\",\"base_code\":\"VND\""),valid.replace("\"base_code\":\"USD\"","\"base_code\":\"VND\""),valid.replace("\"result\":\"success\"","\"result\":\"error\"")})
            assertThatThrownBy(()->parser.parse(bad.getBytes(StandardCharsets.UTF_8),NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->parser.parse(new byte[FxResponseParser.MAX_BYTES+1],NOW)).isInstanceOf(FxException.class);
        assertThatThrownBy(()->parser.parse(new byte[]{(byte)0xc3,(byte)0x28},NOW)).isInstanceOf(FxException.class);
    }
}
