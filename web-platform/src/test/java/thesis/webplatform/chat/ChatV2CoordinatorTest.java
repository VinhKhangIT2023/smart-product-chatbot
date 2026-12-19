package thesis.webplatform.chat;

import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;
import thesis.webplatform.chat.ai.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ChatV2CoordinatorTest {
    @Test void durableReplayPrecedesAllV2Gates(){
        var turns=mock(ChatTurnService.class);var client=mock(AiChatV2Client.class);var v2=mock(ChatV2TurnService.class);var owner=new ChatOwner(null,"a".repeat(64));String conversation=UUID.randomUUID().toString();var input=new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC");
        var old=new ChatTurnService.TurnView(conversation,input.clientTurnId(),"1",UUID.randomUUID().toString(),"UNKNOWN","AI_RESULT_UNKNOWN");when(turns.findExisting(owner,conversation,input)).thenReturn(old);
        var coordinator=new ChatCoordinator(turns,mock(ChatCompletionService.class),Optional.empty(),Optional.of(client),v2,Clock.systemUTC());try{assertThat(coordinator.submit(owner,conversation,input)).isSameAs(old);verify(client).serial();verifyNoMoreInteractions(client);verifyNoInteractions(v2);}finally{coordinator.close();}
    }
    @Test void failedAdmissionNeverCreatesDurableClaimOrBootstraps(){
        var turns=mock(ChatTurnService.class);var client=mock(AiChatV2Client.class);var v2=mock(ChatV2TurnService.class);
        when(client.prepare()).thenThrow(new AiChatException(AiChatException.Code.METADATA_MISMATCH));
        var coordinator=new ChatCoordinator(turns,mock(ChatCompletionService.class),Optional.empty(),Optional.of(client),v2,Clock.systemUTC());try{
            assertThatThrownBy(()->coordinator.submit(new ChatOwner(null,"a".repeat(64)),UUID.randomUUID().toString(),new ChatInput(UUID.randomUUID().toString(),"SYNTHETIC"))).isInstanceOfSatisfying(ChatRequestException.class,e->assertThat(e.code()).isEqualTo("CHAT_PROVIDER_NOT_READY"));
            verifyNoInteractions(v2);verify(turns,never()).claim(any(),any(),any());
        }finally{coordinator.close();}
    }
}
