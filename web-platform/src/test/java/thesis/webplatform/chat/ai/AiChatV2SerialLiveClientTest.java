package thesis.webplatform.chat.ai;

import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;

/** Transport fixtures only: explicit serial live labels do not make paid calls. */
class AiChatV2SerialLiveClientTest extends AiChatV2SerialClientTest {
    @BeforeEach void liveLabel(){sample.path("trace").asObject().put("layer","GUARDED_PROVIDER");}
    @Override String providerMode(){return "GUARDED_SHARED_LEDGER";}
    @Override JsonNode capability(){var value=super.capability();value.asObject().put("provider_mode",providerMode());return value;}
    @Override AiChatV2Client client(){return new AiChatV2Client(base,"Authorization","Bearer "+"t".repeat(43),"fixture-engine",
        sample.path("trace").path("engine_sha256").asString(),sample.path("trace").path("config_epoch").asString(),AiChatV2Client.Composition.BGE_SERIAL_LIVE);}
}
