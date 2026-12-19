package thesis.webplatform.chat;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class Aiu07RollbackConversationTest {
    @Test void rollbackNeverSendsAV2ContextToLegacyEngine(){
        assertThatThrownBy(()->ChatTurnService.requireCompatibleConversation(false,"{\"owner_boundary\":\"fixture\"}"))
            .isInstanceOfSatisfying(ChatRequestException.class,e->{assertThat(e.code()).isEqualTo("CHAT_CONTEXT_CHANGED");});
        assertThatCode(()->ChatTurnService.requireCompatibleConversation(false,null)).doesNotThrowAnyException();
        // V2's full prior-binding/epoch validation remains in ChatV2TurnService.
        assertThatCode(()->ChatTurnService.requireCompatibleConversation(true,"{}" )).doesNotThrowAnyException();
    }
}
