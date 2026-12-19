package thesis.webplatform.payment;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentQueryWorkerTest {
    @Test void workerCannotStartWithoutExplicitScope(){assertThatThrownBy(()->new PaymentQueryWorker(mock(PaymentQueryJobs.class),mock(VnpayQueryClient.class),-1)).hasMessage("VNPAY_QUERY_EXPLICIT_SCOPE_REQUIRED");}
    @Test void schedulerOnlyScansStableNewAttemptBoundary(){
        var jobs=mock(PaymentQueryJobs.class);var client=mock(VnpayQueryClient.class);
        when(jobs.candidatesAfterAttempt(14,10)).thenReturn(List.of());
        var worker=new PaymentQueryWorker(jobs,client,14);
        try{worker.poll();verify(jobs,timeout(2000)).candidatesAfterAttempt(14,10);verify(jobs,never()).candidates(anyInt());verifyNoInteractions(client);}finally{worker.stop();}
    }
}
