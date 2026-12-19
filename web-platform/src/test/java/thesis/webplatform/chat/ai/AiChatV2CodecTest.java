package thesis.webplatform.chat.ai;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class AiChatV2CodecTest {
    @Test void rejectsUnselectedProviderEvenWithCorrectModelAndBinding()throws Exception{
        var body=fixture("search");var expected=expected(body);
        AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected);
        body.path("trace").path("provider_usage").get(0).asObject().put("endpoint","near-ai/fp8");
        assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected)).isInstanceOf(AiChatException.class);
    }
    final JsonMapper json=JsonMapper.builder().build();
    JsonNode fixture(String name)throws Exception {try(var stream=getClass().getResourceAsStream("/aiu05/closing-"+name+"-synthetic.json")){return json.readTree(stream.readAllBytes());}}
    AiChatV2Codec.Expected expected(JsonNode body){var t=body.path("trace");return new AiChatV2Codec.Expected(body.path("session_id").asString(),t.path("engine_version").asString(),t.path("engine_sha256").asString(),t.path("config_epoch").asString(),t.path("catalog_version").asString(),t.path("fx_snapshot_id").asString(),t.path("publication_revision").asLong(),t.path("artifact_identity"),Set.of(AiChatClient.PricingMode.FIXED_VND));}
    @Test void consumesClosingEngineFixturesWithoutMistakingFixedPriceFxForGenerationFx()throws Exception{
        for(String name:List.of("search","details")){var body=fixture(name);var decoded=AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected(body));
            assertThat(decoded.outcome()).isEqualTo("SUCCESS");assertThat(decoded.body()).isEqualTo(body);
            decoded.body().asObject().put("reply","mutated");assertThat(decoded.body()).isEqualTo(body);assertThat(decoded.toString()).doesNotContain("mug");}
    }
    @Test void everyActionSixteenSlotsRequirementsAndWarningsRemainTyped()throws Exception{
        var base=fixture("search");var expected=expected(base);
        for(String action:AiChatV2Codec.ACTIONS){if(action.equals("RETRY"))continue;var body=base.deepCopy();body.asObject().put("action",action);
            body.path("slots").asObject().put("item_role","accessory").putArray("excluded_brands").add("Hãng A");
            body.path("slots").asObject().putArray("requirements").addObject().put("aspect","material").put("value","ceramic").put("polarity","include").put("required",true).put("source","cần ceramic");
            assertThat(AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected).body().path("slots").size()).isEqualTo(16);
        }
        for(String warning:AiChatV2Codec.WARNINGS){var body=base.deepCopy();body.asObject().putArray("warnings").add(warning);AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected);}
    }
    @Test void failuresRequireCompleteMetadataMatchingStatusAndNeverBecomeCompleted()throws Exception{
        var base=fixture("search");var expected=expected(base);
        for(var pair:Map.of("REJECTED",503,"FAILED",502,"UNKNOWN",504).entrySet()){
            var body=base.deepCopy();body.asObject().put("outcome",pair.getKey()).put("action","RETRY").put("error_code","VERIFIER_UNAVAILABLE").putArray("recommended_products");
            if(pair.getKey().equals("REJECTED")){body.path("trace").asObject().put("dispatches",0).putArray("provider_usage");}
            assertThat(AiChatV2Codec.decode(json.writeValueAsBytes(body),pair.getValue(),expected).outcome()).isEqualTo(pair.getKey());
            assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected)).isInstanceOf(AiChatException.class);
            body.path("trace").asObject().remove("engine_sha256");assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(body),pair.getValue(),expected)).isInstanceOf(AiChatException.class);
        }
    }
    @Test void malformedEncodingDuplicatesUnknownVersionsFieldsAndTraceSecretsFailClosed()throws Exception{
        var base=fixture("search");var expected=expected(base);
        for(byte[] raw:List.of(new byte[]{(byte)0xff},"{} {}".getBytes(StandardCharsets.UTF_8),"{\"protocol_version\":2,\"protocol_version\":2}".getBytes(StandardCharsets.UTF_8),new byte[1048577]))
            assertThatThrownBy(()->AiChatV2Codec.decode(raw,200,expected)).isInstanceOf(AiChatException.class);
        for(String field:List.of("protocol_version","action","slots","hard_constraints","trace","recommended_products","warnings")){
            var body=base.deepCopy();body.asObject().put(field,"invalid");assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected)).isInstanceOf(AiChatException.class);
        }
        for(String field:List.of("raw_prompt","owner_boundary","api_key","provider_body")){
            var body=base.deepCopy();body.path("trace").asObject().put(field,"private");assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected)).isInstanceOf(AiChatException.class).hasMessageNotContaining("private");
        }
        var body=base.deepCopy();body.asObject().put("protocol_version",3);assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected)).isInstanceOf(AiChatException.class);
    }
    @Test void boundsSlotsUsageAndPartialEvidenceWithoutPaddingOrTrustingAuditLabels()throws Exception{
        var base=fixture("search");var expected=expected(base);
        var edits=new ArrayList<JsonNode>();
        var body=base.deepCopy();body.path("slots").asObject().put("color","😀".repeat(1001));edits.add(body);
        body=base.deepCopy();body.path("slots").asObject().putArray("excluded_brands").add("x".repeat(101));edits.add(body);
        body=base.deepCopy();body.path("trace").path("evidence").get(0).asObject().put("status","uncertain");edits.add(body);
        body=base.deepCopy();body.path("trace").path("provider_usage").get(0).asObject().put("actual_cost_usd",-1);edits.add(body);
        body=base.deepCopy();body.path("recommended_products").get(0).asObject().put("effective_price_vnd",25000.5);edits.add(body);
        body=base.deepCopy();body.path("recommended_products").get(0).asObject().put("match_type","exact");edits.add(body);
        for(var invalid:edits)assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(invalid),200,expected)).isInstanceOf(AiChatException.class);
        body=base.deepCopy();body.path("trace").asObject().put("verifier_status","PARTIAL");body.asObject().putArray("warnings").add("PARTIAL_VERIFICATION");
        assertThat(AiChatV2Codec.decode(json.writeValueAsBytes(body),200,expected).body().path("recommended_products").size()).isEqualTo(1);
    }
    @Test void aiRevisionIsCheckedIndependentlyOfAnyWebRevision()throws Exception{
        var base=fixture("search");base.path("trace").asObject().put("publication_revision",7);var expected=expected(base);
        AiChatV2Codec.decode(json.writeValueAsBytes(base),200,expected);
        base.path("trace").asObject().put("publication_revision",41);
        assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(base),200,expected)).hasMessage("AI_METADATA_MISMATCH");
    }
    @Test void requirementsBoundsAndFailureDispatchEvidenceCannotBeForged()throws Exception{
        var base=fixture("search");var expected=expected(base);var invalid=new ArrayList<JsonNode>();
        var body=base.deepCopy();body.path("slots").asObject().putArray("requirements").addObject().put("aspect","feature").put("value","x").put("polarity","include").put("required","true").put("source","x");invalid.add(body);
        body=base.deepCopy();var requirements=body.path("slots").asObject().putArray("requirements");for(int i=0;i<25;i++)requirements.addObject().put("aspect","feature").put("value","x"+i).put("polarity","include").put("required",true).put("source","x");invalid.add(body);
        body=base.deepCopy();body.path("slots").asObject().putArray("excluded_brands");for(int i=0;i<21;i++)body.path("slots").path("excluded_brands").asArray().add("Brand"+i);invalid.add(body);
        for(var value:invalid)assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(value),200,expected)).isInstanceOf(AiChatException.class);
        var rejected=base.deepCopy();rejected.asObject().put("outcome","REJECTED").put("action","RETRY").put("error_code","X").putArray("recommended_products");
        assertThatThrownBy(()->AiChatV2Codec.decode(json.writeValueAsBytes(rejected),503,expected)).isInstanceOf(AiChatException.class);
        var usd=base.deepCopy();usd.path("recommended_products").get(0).asObject().put("source_price_usd","1E-12");AiChatV2Codec.decode(json.writeValueAsBytes(usd),200,expected);
    }
}
