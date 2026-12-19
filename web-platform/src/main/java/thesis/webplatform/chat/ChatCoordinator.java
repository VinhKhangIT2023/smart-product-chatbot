package thesis.webplatform.chat;

import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import thesis.webplatform.chat.ai.AiChatClient;
import thesis.webplatform.chat.ai.AiChatException;
import thesis.webplatform.chat.ai.AiChatV2Client;

/** Capacity admission before a durable claim; HTTP runs only in this process's bounded executor. */
@Service
public class ChatCoordinator {
    private static final Logger LOG=LoggerFactory.getLogger(ChatCoordinator.class);
    private final ChatTurnService turns;
    private final ChatCompletionService completions;
    private final Optional<AiChatClient> client;
    private final Optional<AiChatV2Client> v2Client;
    private final ChatV2TurnService v2Turns;
    private final Clock clock;
    private final Semaphore capacity;
    private final ThreadPoolExecutor workers;
    @Value("${thesis.chat.standing.enabled:false}") private boolean standing;
    private java.nio.file.Path rehearsalDrain;
    @Value("${thesis.aiu07.drain-file:}")
    void rehearsalDrain(String path){
        if(path.isEmpty())return;
        var candidate=java.nio.file.Path.of(path).toAbsolutePath().normalize();
        var allowed=java.nio.file.Path.of("tmp/aiu07/web").toAbsolutePath().normalize();
        if(!candidate.getParent().getParent().equals(allowed)||!candidate.getFileName().toString().equals("drain.request"))throw new IllegalArgumentException("AIU07_DRAIN_PATH_INVALID");
        rehearsalDrain=candidate;
    }
    @Autowired
    public ChatCoordinator(ChatTurnService turns,ChatCompletionService completions,ObjectProvider<AiChatClient> client,
            ObjectProvider<AiChatV2Client> v2Client,ChatV2TurnService v2Turns,Clock clock) {
        this(turns,completions,Optional.ofNullable(client.getIfAvailable()),Optional.ofNullable(v2Client.getIfAvailable()),v2Turns,clock);
    }
    public ChatCoordinator(ChatTurnService turns,ChatCompletionService completions,Optional<AiChatClient> client,Clock clock) {
        this(turns,completions,client,Optional.empty(),null,clock);
    }
    public ChatCoordinator(ChatTurnService turns,ChatCompletionService completions,Optional<AiChatClient> client,Optional<AiChatV2Client> v2Client,ChatV2TurnService v2Turns,Clock clock) {
        this.turns=Objects.requireNonNull(turns);this.completions=Objects.requireNonNull(completions);this.client=Objects.requireNonNull(client);this.clock=Objects.requireNonNull(clock);
        this.v2Client=Objects.requireNonNull(v2Client);this.v2Turns=v2Turns;
        if(client.isPresent()&&v2Client.isPresent()||v2Client.isPresent()&&v2Turns==null)throw new IllegalArgumentException("CHAT_PROTOCOL_CONFIGURATION_INVALID");
        // Serial staging admits one turn across running and queued work.
        int slots=v2Client.map(c->c.serial()?1:2).orElse(2);capacity=new Semaphore(slots);
        workers=new ThreadPoolExecutor(slots,slots,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(slots),task->{var thread=new Thread(task,"chat-http-worker");thread.setDaemon(true);return thread;},new ThreadPoolExecutor.AbortPolicy());
    }
    public ChatTurnService.TurnView submit(ChatOwner owner,String conversation,ChatInput input) {
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Chat submission must run outside caller transaction.");
        var existing=turns.findExisting(owner,conversation,input);if(existing!=null)return existing;
        if(rehearsalDrain!=null&&java.nio.file.Files.exists(rehearsalDrain))throw new ChatRequestException(503,"CHAT_PROVIDER_NOT_READY","Phiên tư vấn đang dừng an toàn. Nội dung đã lưu vẫn xem được.");
        if(client.isEmpty()&&v2Client.isEmpty())throw new ChatRequestException(503,"AI_UNAVAILABLE","Dịch vụ tư vấn chưa được cấu hình; tin nhắn chưa được gửi.");
        AiChatV2Client.Prepared prepared;
        if(v2Client.isPresent())turns.requireCatalogReadyForChat();
        try{prepared=v2Client.isPresent()?v2Client.orElseThrow().prepare():null;}
        catch(RuntimeException failure){throw new ChatRequestException(503,"CHAT_PROVIDER_NOT_READY","Dịch vụ tư vấn chưa sẵn sàng; tin nhắn chưa được gửi.");}
        if(standing&&client.isPresent())client.orElseThrow().checkAdmission();
        if(workers.isShutdown()||!capacity.tryAcquire()) {
            // An admission racing with the first lookup may now have become a replay.
            existing=turns.findExisting(owner,conversation,input);if(existing!=null)return existing;
            throw new ChatRequestException(503,"CHAT_CAPACITY","Dịch vụ tư vấn đang bận; tin nhắn chưa được gửi.");
        }
        if(prepared!=null){
            ChatV2TurnService.Admission admitted;
            try{admitted=v2Turns.claim(owner,conversation,input,prepared);}catch(RuntimeException failure){capacity.release();throw failure;}
            if(admitted.claim()==null){capacity.release();return admitted.turn();}
            var work=new V2Work(admitted.claim());
            try{workers.execute(work);}catch(RejectedExecutionException rejected){work.cancelBeforeStart();return turns.read(owner,conversation,input.clientTurnId());}
            return admitted.turn();
        }
        ChatTurnService.Admission admission;
        try {admission=turns.claim(owner,conversation,input);}
        catch(RuntimeException failure){capacity.release();throw failure;}
        if(admission.claim()==null){capacity.release();return admission.turn();}
        var work=new Work(admission.claim());
        try {workers.execute(work);}
        catch(RejectedExecutionException rejected){work.cancelBeforeStart();return turns.read(owner,conversation,input.clientTurnId());}
        return admission.turn();
    }
    private interface Cancellable extends Runnable {void cancelBeforeStart();}
    private final class Work implements Cancellable {
        private final ChatTurnService.Claim claim;
        private Work(ChatTurnService.Claim claim){this.claim=claim;}
        public void run() {
            LocalDateTime finished=null;long duration=0;boolean observed=false;
            try {
                var started=turns.beginCall(claim);if(started==null)return;
                var request=new AiChatClient.Request(claim.input(),claim.aiSessionId(),claim.generationPublicId(),claim.fxPublicId(),claim.allowedModes());
                AiChatClient.Result result;long before=System.nanoTime();
                try {result=client.orElseThrow().execute(request);}
                finally {duration=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before);finished=now();observed=true;}
                if(!completions.complete(claim,result,started,finished,duration))recordUnknown(finished,duration,observed);
            } catch(RuntimeException failure) {
                String code=safeCode(failure);
                // Exception text/stack may contain JDBC values or upstream credentials: log only known codes and request ID.
                LOG.warn("Chat worker stopped: request_id={}, code={}",claim.requestId(),code);
                recordUnknown(finished,duration,observed);
            } finally {capacity.release();}
        }
        private void recordUnknown(LocalDateTime finished,long duration,boolean observed) {
            try {if(observed)turns.markUnknownObserved(claim,finished,duration);else turns.markUnknown(claim);}
            catch(RuntimeException failure){LOG.error("Chat outcome could not be persisted; lease recovery required: request_id={}, code={}",claim.requestId(),safeCode(failure));}
        }
        public void cancelBeforeStart(){try {recordUnknown(null,0,false);}finally {capacity.release();}}
    }
    private final class V2Work implements Cancellable {
        private final ChatV2TurnService.Claim claim;
        V2Work(ChatV2TurnService.Claim claim){this.claim=claim;}
        public void run(){
            LocalDateTime started=null,finished=null;long duration=0;boolean observed=false;
            try{
                var adapter=v2Client.orElseThrow();String sid=claim.turn().aiSessionId();
                if(sid==null){sid=adapter.bootstrap(claim.prepared(),claim.binding(),claim.turn().allowedModes());if(!v2Turns.bindSession(claim,sid)){turns.markUnknown(claim.turn());return;}}
                adapter.recheck(claim.prepared());started=v2Turns.beginCall(claim,sid);if(started==null){turns.markUnknown(claim.turn());return;}
                long before=System.nanoTime();thesis.webplatform.chat.ai.AiChatV2Codec.Decoded result;
                try{result=adapter.execute(claim.prepared(),claim.binding(),sid,claim.turn().input(),claim.turn().allowedModes());}
                finally{duration=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before);finished=now();observed=true;}
                if(!v2Turns.complete(claim,result,started,finished,duration))turns.markUnknownObserved(claim.turn(),finished,duration);
            }catch(RuntimeException failure){
                LOG.warn("Chat v2 worker stopped: request_id={}, code={}",claim.turn().requestId(),safeCode(failure));
                try{if(started==null){if(!v2Turns.rejectBeforeDispatch(claim))turns.markUnknown(claim.turn());}
                    else if(observed)turns.markUnknownObserved(claim.turn(),finished,duration);else turns.markUnknown(claim.turn());}
                catch(RuntimeException persistence){LOG.error("Chat v2 lease recovery required: request_id={}, code={}",claim.turn().requestId(),safeCode(persistence));}
            }finally{capacity.release();}
        }
        public void cancelBeforeStart(){try{if(!v2Turns.rejectBeforeDispatch(claim))turns.markUnknown(claim.turn());}finally{capacity.release();}}
    }
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private static String safeCode(RuntimeException failure){return failure instanceof AiChatException ai?"AI_"+ai.code().name():failure instanceof ChatRequestException chat?chat.code():failure instanceof DataAccessException?"CHAT_DATABASE_UNAVAILABLE":"CHAT_WORKER_FAILURE";}
    @PreDestroy
    public void close() {
        // Interrupt only our own workers; no retry. Queued claims become UNKNOWN without an HTTP attempt.
        for(var task:workers.shutdownNow())((Cancellable)task).cancelBeforeStart();
        try {if(!workers.awaitTermination(5,TimeUnit.SECONDS))LOG.error("Chat workers still stopping; lease recovery protects outstanding claims (CHAT_SHUTDOWN_PENDING).");}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
    }
}
