package thesis.webplatform.payment;

import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.http.CacheControl;
import org.springframework.web.bind.annotation.*;
import thesis.webplatform.config.ApiResponses;

@RestController
public class PaymentAvailabilityController {
    private final ObjectProvider<PaymentAvailability> availability;
    public PaymentAvailabilityController(ObjectProvider<PaymentAvailability> availability){this.availability=availability;}
    @GetMapping("/api/payments/readiness")
    public ResponseEntity<Map<String,Object>> readiness(){
        var value=availability.getIfAvailable();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponses.success(Map.of("ready",value!=null&&value.ready())));
    }
}
