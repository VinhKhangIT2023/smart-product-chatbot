package thesis.webplatform.checkout;

import java.math.BigDecimal;
import java.util.List;
import thesis.webplatform.pricing.VndPricing;

/** Reuses exact VND arithmetic. Provider wire size is a separate bound from SQL DECIMAL20. */
public final class CheckoutMoney {
    private static final BigDecimal MAX_TOTAL=new BigDecimal("9999999999");
    private CheckoutMoney() {}
    public static BigDecimal line(BigDecimal unit,long quantity){return VndPricing.lineTotal(unit,quantity);}
    public static BigDecimal total(List<BigDecimal> lines){
        if(lines==null||lines.isEmpty())throw invalid();BigDecimal total=BigDecimal.ZERO;
        for(BigDecimal line:lines){if(line==null||line.signum()<=0||line.stripTrailingZeros().scale()>0)throw invalid();total=total.add(line);}
        return checked(total);
    }
    public static String wireAmount(BigDecimal total){return checked(total).multiply(BigDecimal.valueOf(100)).toPlainString();}
    private static BigDecimal checked(BigDecimal total){
        if(total==null||total.signum()<=0||total.stripTrailingZeros().scale()>0||total.compareTo(MAX_TOTAL)>0)throw invalid();return total.setScale(0);
    }
    private static CheckoutRequestException invalid(){return new CheckoutRequestException(409,"CHECKOUT_AMOUNT_OUT_OF_RANGE","Tổng tiền chưa hợp lệ hoặc vượt giới hạn thanh toán sandbox; chưa tạo đơn.");}
}
