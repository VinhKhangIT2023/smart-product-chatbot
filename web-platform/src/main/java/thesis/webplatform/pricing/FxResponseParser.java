package thesis.webplatform.pricing;

import java.math.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.*;
import java.time.*;
import java.util.HexFormat;
import org.springframework.stereotype.Component;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class FxResponseParser {
    public static final int MAX_BYTES=64*1024;
    public static final String PROVIDER="ExchangeRate-API";
    public static final String PROVIDER_URI="https://www.exchangerate-api.com";
    private final ObjectMapper json=JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).build();
    public record Fetched(BigDecimal rate,Instant sourceUpdatedAt,Instant nextUpdateAt,Instant fetchedAt,long eolUnix,String responseHash) {}
    public Fetched parse(byte[] body,Instant fetchedAt) {
        if(body==null || body.length==0 || body.length>MAX_BYTES) throw new FxException("FX_RESPONSE_SIZE_INVALID");
        try {
            var text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
            var root=json.readTree(text);
            if(!root.isObject() || !"success".equals(string(root,"result")) || !"USD".equals(string(root,"base_code"))
                    || !PROVIDER_URI.equals(string(root,"provider"))) throw new FxException("FX_PROVIDER_RESPONSE_INVALID");
            var rates=root.get("rates"); var vnd=rates==null ? null : rates.get("VND");
            if(rates==null || !rates.isObject() || vnd==null || !vnd.isNumber()) throw new FxException("FX_RATE_INVALID");
            BigDecimal rate=new BigDecimal(vnd.asString());
            if(rate.signum()<=0 || rate.stripTrailingZeros().scale()>12 || rate.precision()-rate.scale()>12) throw new FxException("FX_RATE_INVALID");
            long last=integer(root,"time_last_update_unix"),next=integer(root,"time_next_update_unix"),eol=integer(root,"time_eol_unix");
            if(last<=0 || next<=last || eol<0 || (eol!=0 && eol<=fetchedAt.getEpochSecond())) throw new FxException("FX_TIME_INVALID");
            Instant updated=Instant.ofEpochSecond(last),nextUpdate=Instant.ofEpochSecond(next);
            if(updated.isAfter(fetchedAt) || VndPricing.age(updated,fetchedAt)==VndPricing.FxAge.UNAVAILABLE
                    || LocalDateTime.ofInstant(nextUpdate,ZoneOffset.UTC).getYear()>9999) throw new FxException("FX_TIME_INVALID");
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            return new Fetched(rate,updated,nextUpdate,fetchedAt,eol,hash);
        }catch(FxException e){throw e;}
        catch(Exception e){throw new FxException("FX_RESPONSE_INVALID");}
    }
    private String string(JsonNode root,String field) {
        var n=root.get(field); if(n==null || !n.isString()) throw new FxException("FX_PROVIDER_RESPONSE_INVALID");return n.asString();
    }
    private long integer(JsonNode root,String field) {
        var n=root.get(field);if(n==null || !n.isIntegralNumber() || !n.canConvertToLong()) throw new FxException("FX_TIME_INVALID");return n.asLong();
    }
}
