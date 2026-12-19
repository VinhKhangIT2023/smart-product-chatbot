package thesis.webplatform.pricing;

import java.math.*;
import java.time.*;

/** Exact money and source-age policy; fetching does not publish prices. */
public final class VndPricing {
    public enum Mode { USD_DERIVED,FIXED_VND }
    public enum FxAge { CURRENT,STALE,UNAVAILABLE }
    private static final BigDecimal MAX=new BigDecimal("99999999999999999999");
    private VndPricing() {}
    public static FxAge age(Instant sourceUpdatedAt,Instant now) {
        if(sourceUpdatedAt==null || sourceUpdatedAt.isAfter(now)) return FxAge.UNAVAILABLE;
        Duration age=Duration.between(sourceUpdatedAt,now);
        if(age.compareTo(Duration.ofHours(72))>0) return FxAge.UNAVAILABLE;
        return age.compareTo(Duration.ofHours(24))>0 ? FxAge.STALE : FxAge.CURRENT;
    }
    public static BigDecimal unitPrice(Mode mode,BigDecimal usd,BigDecimal fixedVnd,
                                       BigDecimal rate,Instant sourceUpdatedAt,Instant now) {
        BigDecimal value;
        if(mode==Mode.FIXED_VND) value=fixedVnd;
        else {
            if(mode!=Mode.USD_DERIVED || usd==null || usd.signum()<=0 || rate==null || rate.signum()<=0
                    || age(sourceUpdatedAt,now)==FxAge.UNAVAILABLE) throw new FxException("FX_PRICE_UNAVAILABLE");
            value=usd.multiply(rate).setScale(0,RoundingMode.HALF_UP);
        }
        if(value==null || value.signum()<=0 || value.stripTrailingZeros().scale()>0 || value.compareTo(MAX)>0) throw new FxException("VND_PRICE_OUT_OF_RANGE");
        return value.setScale(0,RoundingMode.UNNECESSARY);
    }
    public static BigDecimal lineTotal(BigDecimal unitVnd,long quantity) {
        if(quantity<=0) throw new FxException("QUANTITY_INVALID");
        if(unitVnd==null || unitVnd.signum()<=0 || unitVnd.stripTrailingZeros().scale()>0) throw new FxException("VND_PRICE_OUT_OF_RANGE");
        BigDecimal total=unitVnd.multiply(BigDecimal.valueOf(quantity));
        if(total.compareTo(MAX)>0) throw new FxException("VND_TOTAL_OUT_OF_RANGE");
        return total.setScale(0,RoundingMode.UNNECESSARY);
    }
}
