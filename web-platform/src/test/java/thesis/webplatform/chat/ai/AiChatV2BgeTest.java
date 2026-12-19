package thesis.webplatform.chat.ai;

import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.*;
import static org.assertj.core.api.Assertions.*;

class AiChatV2BgeTest {
    final ObjectMapper json=new ObjectMapper();
    JsonNode fixture()throws Exception{try(var stream=getClass().getResourceAsStream("/aiu06/synthetic-search-bge.json")){return json.readTree(stream.readAllBytes());}}
    AiChatV2Codec.Expected expected(JsonNode body){var trace=body.path("trace");return new AiChatV2Codec.Expected(body.path("session_id").asString(),trace.path("engine_version").asString(),trace.path("engine_sha256").asString(),trace.path("config_epoch").asString(),trace.path("catalog_version").asString(),trace.path("fx_snapshot_id").asString(),trace.path("publication_revision").asLong(),trace.path("artifact_identity"),Set.of(AiChatClient.PricingMode.FIXED_VND));}
    @Test void readsExplicitBgeSyntheticTraceWithoutCpuWarningOrFakePaidClaim()throws Exception{
        var body=fixture();assertThat(AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected(body)).outcome()).isEqualTo("SUCCESS");
        assertThat(body.path("warnings").toString()).doesNotContain("RERANKER_OFF");
        assertThat(body.path("trace").path("layer").asString()).isEqualTo("SYNTHETIC_PROVIDER_BGE");
    }
    @Test void mismatchedBgePinsCpuLabelsAndUnknownIdentityFieldsFailClosed()throws Exception{
        var base=fixture();var invalid=new ArrayList<JsonNode>();
        var p=base.deepCopy();p.path("trace").asObject().put("layer","SYNTHETIC_PROVIDER_CPU_CHECKPOINT");invalid.add(p);
        p=base.deepCopy();p.path("trace").asObject().put("ranking_mode","hybrid_rrf");invalid.add(p);
        p=base.deepCopy();p.path("trace").path("artifact_identity").path("reranker").asObject().put("revision","bad");invalid.add(p);
        p=base.deepCopy();p.path("trace").path("artifact_identity").asObject().put("unknown",true);invalid.add(p);
        for(var value:invalid)assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(value),200,expected(value))).isInstanceOf(AiChatException.class);
    }
    @Test void noLiveCompositionCanBeSelectedWithoutFutureAuthorizationImplementation(){
        assertThatThrownBy(()->AiChatV2Client.Composition.valueOf("BGE_GUARDED")).isInstanceOf(IllegalArgumentException.class);
    }
}
