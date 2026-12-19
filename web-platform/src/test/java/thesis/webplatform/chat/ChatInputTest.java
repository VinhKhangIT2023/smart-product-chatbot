package thesis.webplatform.chat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

class ChatInputTest {
    private final String turn="abcdef01-2345-4678-9234-abcdef012345";
    private final JsonMapper json=JsonMapper.builder().build();
    @Test void countsUnicodeCodepointsAndPreservesMultilineNeeds(){
        assertThat(new ChatInput(turn,"🍚".repeat(2000)).message().length()).isEqualTo(4000);
        assertThatThrownBy(()->new ChatInput(turn,"🍚".repeat(2001))).isInstanceOf(ChatRequestException.class);
        assertThat(new ChatInput(turn," \u00a0\u2003Tôi cần đồ bếp\nngân sách 200000\t\u0085 ").message()).isEqualTo("Tôi cần đồ bếp\nngân sách 200000");
        assertThat(new ChatInput(turn,"Màu: trắng  hoặc xanh").message()).isEqualTo("Màu: trắng  hoặc xanh");
    }
    @Test void blankNullNulAndUnpairedSurrogatesAreRejectedWithoutEchoingMessage(){
        for(String value:new String[]{null,""," \t\n\u00a0\u2003\u0085","secret\0","\ud800","\udc00","test\ud800x"}){
            assertThatThrownBy(()->new ChatInput(turn,value)).isInstanceOf(ChatRequestException.class).hasMessage("Tin nhắn cần 1–2.000 ký tự và mã lượt hợp lệ.");
        }
        assertThat(new ChatInput(turn,"private demo need").toString()).doesNotContain("private demo need",turn);
    }
    @Test void requiresCanonicalClientUuidWithoutAcceptingShortOrUppercaseAliases(){
        for(String value:new String[]{null,"invalid","1-1-1-1-1",turn.toUpperCase()," "+turn})assertThatThrownBy(()->new ChatInput(value,"hello")).isInstanceOf(ChatRequestException.class);
        assertThat(new ChatInput(turn,"hello").clientTurnId()).isEqualTo(turn);
    }
    @Test void onlyMessageAndClientTurnAreAcceptedFromBrowser(){
        var valid=json.createObjectNode().put("client_turn_id",turn).put("message","hello");
        assertThat(ChatInput.from(valid)).isEqualTo(new ChatInput(turn,"hello"));
        for(String field:new String[]{"account_id","guest_session_hash","session_id","catalog_version","slots","history"})assertThatThrownBy(()->ChatInput.from(valid.deepCopy().put(field,"client controlled"))).isInstanceOf(ChatRequestException.class);
        for(var invalid:new tools.jackson.databind.JsonNode[]{null,json.createArrayNode(),valid.deepCopy().put("message",123),valid.deepCopy().putNull("message"),json.createObjectNode().put("message","hello")})assertThatThrownBy(()->ChatInput.from(invalid)).isInstanceOf(ChatRequestException.class);
    }
}
