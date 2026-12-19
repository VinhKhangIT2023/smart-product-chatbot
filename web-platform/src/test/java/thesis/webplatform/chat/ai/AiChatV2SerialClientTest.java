package thesis.webplatform.chat.ai;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import thesis.webplatform.chat.ChatInput;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.*;

/** Same loopback outcomes and no replay contract under the serial identity. */
class AiChatV2SerialClientTest extends AiChatV2ClientTest {
    @BeforeEach void serialFixture()throws Exception{
        try(var stream=getClass().getResourceAsStream("/aiu06/synthetic-search-bge-serial.json")){sample=json.readTree(stream.readAllBytes());}
    }
    @Override JsonNode capability(){var cap=super.capability();cap.asObject().put("bge","BGE_V2_M3_CPU_FP32_SERIAL");return cap;}
    @Override AiChatV2Client client(){return new AiChatV2Client(base,"Authorization","Bearer "+"t".repeat(43),"fixture-engine",
        sample.path("trace").path("engine_sha256").asString(),sample.path("trace").path("config_epoch").asString(),AiChatV2Client.Composition.BGE_SERIAL_SYNTHETIC);}
    @Test void serialWholeDeadlineHasApprovedHeadroomAndLegacyProfileStaysBounded(){
        long before=System.nanoTime();var prepared=client().prepare();long after=System.nanoTime();
        assertThat(prepared.deadline()).isBetween(before+TimeUnit.SECONDS.toNanos(435),after+TimeUnit.SECONDS.toNanos(435));
        assertThat(AiChatV2Client.Composition.BGE_SERIAL_SYNTHETIC.httpSeconds()).isEqualTo(430);
        assertThat(AiChatV2Client.Composition.BGE_SERIAL_SYNTHETIC.leaseSeconds()).isEqualTo(480);
        assertThat(AiChatV2Client.Composition.BGE_SYNTHETIC.wholeSeconds()).isEqualTo(95);
        assertThat(AiChatV2Client.Composition.BGE_SYNTHETIC.httpSeconds()).isEqualTo(90);
        assertThat(AiChatV2Client.Composition.BGE_SYNTHETIC.leaseSeconds()).isEqualTo(120);
    }
    @Test void serialAndResidentProofCannotCrossModesEvenWithMatchingOuterMetadata(){
        sample.path("trace").asObject().put("engine_version","aiu06-bge-v1");
        assertThatThrownBy(()->client().prepare()).hasMessage("AI_METADATA_MISMATCH");
        assertThat(posts).isEmpty();
    }
    @Test void serialNoVerifiedMatchIsACompletedProtocolOutcomeWithoutPaddingOrReplay(){
        sample.asObject().putArray("recommended_products");
        sample.asObject().putArray("warnings").add("NO_VERIFIED_MATCH");
        sample.path("trace").asObject().putArray("evidence");
        sample.path("trace").asObject().put("verifier_status","COMPLETE");
        var adapter=client();var ready=adapter.prepare();String session=adapter.bootstrap(ready,binding(),modes());
        var result=adapter.execute(ready,binding(),session,new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC no-match"),modes());
        assertThat(result.outcome()).isEqualTo("SUCCESS");
        assertThat(result.body().path("recommended_products").isEmpty()).isTrue();
        assertThat(result.body().path("warnings").get(0).asString()).isEqualTo("NO_VERIFIED_MATCH");
        assertThat(turns).hasValue(1);assertThat(bootstraps).hasValue(1);
    }
}
