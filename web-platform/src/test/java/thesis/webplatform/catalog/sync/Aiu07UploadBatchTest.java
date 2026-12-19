package thesis.webplatform.catalog.sync;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

class Aiu07UploadBatchTest {
    final String version="bbbedd55-d897-44f1-a584-25b4a9e693d2",parent="0f52416d-afa6-4203-a59d-1e4b046530c9",
        job="bb20e57c-7771-42ef-9b5e-6f99d6291039",hash="af1c1ce7abf4fe6da8744634a1bdced2afc6fe6ca767ce95b14cd5564f498838";
    Aiu07RehearsalOperator.UploadResumePin pin(){return new Aiu07RehearsalOperator.UploadResumePin(version,parent,job,hash,58,27,0,null);}
    Map<String,Object> row(int chunk,long revision){
        var r=new HashMap<String,Object>();r.put("version",version);r.put("parent",parent);r.put("job",job);r.put("manifest_hash",hash);
        r.put("revision",revision);r.put("next_chunk",chunk);r.put("attempts",0);r.put("error_code",null);r.put("lease_until",null);
        r.put("state","UPLOADING");r.put("phase",chunk==37?"PREPARE":"CHUNKS");r.put("chunk_count",37);
        r.put("publication_state","AVAILABLE");r.put("active_version",parent);return r;
    }
    @Test void acceptsOnlyTheExactNormalUploadCheckpoint(){
        assertThatCode(()->Aiu07RehearsalOperator.requireUploadBatch(row(27,58),pin())).doesNotThrowAnyException();
        var changes=Map.<String,Object>ofEntries(Map.entry("version","other"),Map.entry("parent","other"),Map.entry("job","other"),
            Map.entry("manifest_hash","0".repeat(64)),Map.entry("revision",59L),Map.entry("next_chunk",28),Map.entry("attempts",1),
            Map.entry("error_code","SYNC_NETWORK_FAILURE"),Map.entry("lease_until","owned"),Map.entry("phase","PREPARE"),
            Map.entry("state","RETRY"),Map.entry("active_version","other"),Map.entry("chunk_count",38));
        changes.forEach((key,value)->{var r=row(27,58);r.put(key,value);
            assertThatThrownBy(()->Aiu07RehearsalOperator.requireUploadBatch(r,pin())).isInstanceOf(CatalogSyncException.class);});
    }
    @Test void uploadsRemainingChunksOutsideTransactionsAndStopsBeforePrepare(){run(false,false);}
    @Test void httpFailureIsRecordedOnceAndNeverRetried(){run(true,false);}
    @Test void lostProgressCasCannotSendTheNextChunk(){run(false,true);}
    void run(boolean failure,boolean lostCas){
        var jdbc=mock(JdbcTemplate.class);var sync=mock(CatalogSyncJobs.class);var http=mock(CatalogSyncHttpClient.class);
        var tm=mock(PlatformTransactionManager.class);boolean[] active={false};int[] cursor={35};long[] revision={74};
        when(tm.getTransaction(any())).thenAnswer(i->{assertThat(active[0]).isFalse();active[0]=true;return new SimpleTransactionStatus();});
        doAnswer(i->{active[0]=false;return null;}).when(tm).commit(any());
        when(jdbc.queryForList(anyString())).thenAnswer(i->List.of(row(cursor[0],revision[0])));
        when(jdbc.queryForMap(anyString(),eq(version))).thenAnswer(i->row(cursor[0],revision[0]));
        when(jdbc.queryForObject(anyString(),eq(String.class))).thenReturn("AVAILABLE");
        when(sync.claimDue()).thenAnswer(i->{assertThat(active[0]).isTrue();return Optional.of(new CatalogSyncJobs.Claim(1,2,version,job,"lease",revision[0]+1,82,"CHUNKS",cursor[0],hash,37));});
        when(sync.requestBody(any())).thenReturn(new byte[]{1});
        when(http.execute(eq(version),eq("CHUNKS"),anyInt(),any())).thenAnswer(i->{assertThat(active[0]).isFalse();
            if(failure)throw new CatalogSyncException("SYNC_NETWORK_FAILURE");return JsonMapper.builder().build().readTree("{}");});
        doAnswer(i->{assertThat(active[0]).isFalse();if(!lostCas){cursor[0]++;revision[0]+=2;}return !lostCas;}).when(sync).progress(any(),isNull());
        var env=new MockEnvironment().withProperty("thesis.aiu07.upload-job",job).withProperty("thesis.aiu07.upload-hash",hash)
            .withProperty("thesis.aiu07.upload-revision","74").withProperty("thesis.aiu07.upload-chunk","35");env.setActiveProfiles("aiu07-demo");
        var op=new Aiu07RehearsalOperator(null,jdbc,env,null,null,sync,null,http,null,null,tm,JsonMapper.builder().build(),null,null,null);
        ReflectionTestUtils.setField(op,"parent",parent);ReflectionTestUtils.setField(op,"successor",version);
        if(failure||lostCas)assertThatThrownBy(()->ReflectionTestUtils.invokeMethod(op,"uploadChunks")).isInstanceOf(CatalogSyncException.class);
        else{Map<?,?> result=ReflectionTestUtils.invokeMethod(op,"uploadChunks");assertThat(result.get("stopped_before_prepare")).isEqualTo(true);assertThat(cursor[0]).isEqualTo(37);}
        verify(sync,times(failure||lostCas?1:2)).claimDue();
        verify(http,never()).execute(anyString(),eq("PREPARE"),anyInt(),any());
        verify(sync,times(failure?1:0)).fail(any(),any());
    }
}
