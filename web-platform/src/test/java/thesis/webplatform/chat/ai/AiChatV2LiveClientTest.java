package thesis.webplatform.chat.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import static org.assertj.core.api.Assertions.*;

/** Contract fixtures on a local HTTP server. No provider, key or paid authority. */
class AiChatV2LiveClientTest extends AiChatV2BgeClientTest {
    boolean syntheticCapability;
    @BeforeEach void useLiveContractLabel(){sample.path("trace").asObject().put("layer","GUARDED_PROVIDER");}
    @Override String providerMode(){return "GUARDED_SHARED_LEDGER";}
    @Override JsonNode capability(){var cap=super.capability();cap.asObject().put("provider_mode",syntheticCapability?"SYNTHETIC_NO_PAID_GRANT":providerMode());return cap;}
    @Override AiChatV2Client client(){return new AiChatV2Client(base,"Authorization","Bearer "+"t".repeat(43),"fixture-engine",
        sample.path("trace").path("engine_sha256").asString(),sample.path("trace").path("config_epoch").asString(),AiChatV2Client.Composition.BGE_LIVE);}
    @Test void liveConfigurationRejectsSyntheticCapabilityBeforeBootstrap(){
        syntheticCapability=true;assertThatThrownBy(()->client().prepare()).hasMessage("AI_METADATA_MISMATCH");assertThat(posts).isEmpty();
    }
    @Test void syntheticConfigurationRejectsLiveCapabilityBeforeBootstrap(){
        var synthetic=new AiChatV2Client(base,"Authorization","Bearer "+"t".repeat(43),"fixture-engine",sample.path("trace").path("engine_sha256").asString(),sample.path("trace").path("config_epoch").asString(),AiChatV2Client.Composition.BGE_SYNTHETIC);
        assertThatThrownBy(synthetic::prepare).hasMessage("AI_METADATA_MISMATCH");assertThat(posts).isEmpty();
    }
}
