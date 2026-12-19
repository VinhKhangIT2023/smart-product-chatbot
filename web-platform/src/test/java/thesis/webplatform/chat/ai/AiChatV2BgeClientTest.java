package thesis.webplatform.chat.ai;

import org.junit.jupiter.api.BeforeEach;
import tools.jackson.databind.JsonNode;

/** Apply the same six real-loopback lifecycle/error/deadline cases to BGE mode. */
class AiChatV2BgeClientTest extends AiChatV2ClientTest {
    @BeforeEach void useBgeFixture()throws Exception{
        try(var stream=getClass().getResourceAsStream("/aiu06/synthetic-search-bge.json")){sample=json.readTree(stream.readAllBytes());}
    }
    @Override JsonNode capability(){var cap=super.capability();cap.asObject().put("bge","BGE_V2_M3_CPU_FP32");return cap;}
    @Override AiChatV2Client client(){return new AiChatV2Client(base,"Authorization","Bearer "+"t".repeat(43),"fixture-engine",
        sample.path("trace").path("engine_sha256").asString(),sample.path("trace").path("config_epoch").asString(),AiChatV2Client.Composition.BGE_SYNTHETIC);}
}
