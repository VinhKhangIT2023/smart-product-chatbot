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

class Aiu07UploadResumeTest {
    private Aiu07RehearsalOperator.UploadResumePin pin(){return new Aiu07RehearsalOperator.UploadResumePin(
        "0f52416d-afa6-4203-a59d-1e4b046530c9","23c9c38e-13bd-484e-8c93-267748ae54a1",
        "8c630e99-8d2a-45b0-a722-af5ac4ef25cb","944344d2a26b460ac91daf2e46f34eee0b5aee7a8920977d54c949e0731cb656",40,18,1,"SYNC_NETWORK_FAILURE");}
    private Map<String,Object> row(){
        var p=pin();var r=new HashMap<String,Object>();
        r.put("version",p.version());r.put("parent",p.parent());r.put("job",p.job());r.put("manifest_hash",p.hash());
        r.put("revision",40L);r.put("next_chunk",18);r.put("attempts",1);r.put("error_code",p.error());
        r.put("state","RETRY");r.put("phase","CHUNKS");r.put("chunk_count",37);r.put("lease_until",null);
        r.put("publication_state","AVAILABLE");r.put("active_version",p.parent());return r;
    }
    @Test void exactStoppedUploadCheckpointIsEligibleForOneNormalChunk(){
        assertThatCode(()->Aiu07RehearsalOperator.requireUploadResume(row(),pin())).doesNotThrowAnyException();
    }
    @Test void firstChunkAfterRetainedManifestUsesTheSameExactResumeFence(){
        var p=pin();var first=new Aiu07RehearsalOperator.UploadResumePin(p.version(),p.parent(),p.job(),p.hash(),4,0,1,p.error());
        var r=row();r.put("revision",4L);r.put("next_chunk",0);
        assertThatCode(()->Aiu07RehearsalOperator.requireUploadResume(r,first)).doesNotThrowAnyException();
        r.put("revision",5L);
        assertThatThrownBy(()->Aiu07RehearsalOperator.requireUploadResume(r,first)).isInstanceOf(CatalogSyncException.class);
    }
    @Test void changedIdentityOrCursorOrRetryCannotBeReused(){
        var changes=Map.<String,Object>of("version","other","parent","other","job","other","manifest_hash","0".repeat(64),
            "revision",41L,"next_chunk",19,"attempts",2,"error_code","SYNC_OTHER");
        changes.forEach((key,value)->{var r=row();r.put(key,value);
            assertThatThrownBy(()->Aiu07RehearsalOperator.requireUploadResume(r,pin())).isInstanceOf(CatalogSyncException.class);});
    }
    @Test void failedBuildPublicationChangeOrLiveLeaseIsNeverAnUploadResume(){
        for(var change:List.of(Map.entry("state","FAILED"),Map.entry("phase","PREPARE"),Map.entry("phase","STATUS"),
                Map.entry("publication_state","ERROR"),Map.entry("active_version","other"),Map.entry("lease_until","owned"))){
            var r=row();r.put(change.getKey(),change.getValue());
            assertThatThrownBy(()->Aiu07RehearsalOperator.requireUploadResume(r,pin())).isInstanceOf(CatalogSyncException.class);
        }
    }
    @Test void invalidNumbersAndMissingFieldsCannotBecomeAuthority(){
        for(String key:List.of("revision","next_chunk","attempts","chunk_count")){
            var r=row();r.remove(key);
            assertThatThrownBy(()->Aiu07RehearsalOperator.requireUploadResume(r,pin())).isInstanceOf(CatalogSyncException.class);
        }
    }
    @Test void checkpointAndLeaseAreAtomicWhileChunkHttpRunsAfterCommit(){
        var p=pin();var jdbc=mock(JdbcTemplate.class);var sync=mock(CatalogSyncJobs.class);
        var http=mock(CatalogSyncHttpClient.class);var tm=mock(PlatformTransactionManager.class);boolean[] active={false};
        when(tm.getTransaction(any())).thenAnswer(i->{active[0]=true;return new SimpleTransactionStatus();});
        doAnswer(i->{active[0]=false;return null;}).when(tm).commit(any());
        var env=new MockEnvironment().withProperty("thesis.aiu07.resume-job",p.job()).withProperty("thesis.aiu07.resume-hash",p.hash())
            .withProperty("thesis.aiu07.resume-revision","40").withProperty("thesis.aiu07.resume-chunk","18")
            .withProperty("thesis.aiu07.resume-attempts","1").withProperty("thesis.aiu07.resume-error",p.error());
        env.setActiveProfiles("aiu07-demo");var after=row();after.put("next_chunk",19);after.put("state","UPLOADING");
        when(jdbc.queryForList(anyString())).thenReturn(List.of(row()),List.of(after));
        when(jdbc.queryForMap(anyString(),eq(p.version()))).thenReturn(row(),after);
        when(jdbc.queryForObject(anyString(),eq(String.class))).thenReturn("AVAILABLE");
        var claim=new CatalogSyncJobs.Claim(1,2,p.version(),p.job(),"lease",41,80,"CHUNKS",18,p.hash(),37);
        when(sync.claimDue()).thenAnswer(i->{assertThat(active[0]).isTrue();return Optional.of(claim);});
        byte[] body={1};when(sync.requestBody(claim)).thenReturn(body);
        when(http.execute(p.version(),"CHUNKS",18,body)).thenAnswer(i->{assertThat(active[0]).isFalse();return JsonMapper.builder().build().readTree("{}");});
        var op=new Aiu07RehearsalOperator(null,jdbc,env,null,null,sync,null,http,null,null,tm,JsonMapper.builder().build(),null,null,null);
        ReflectionTestUtils.setField(op,"action","resume-upload");ReflectionTestUtils.setField(op,"parent",p.parent());ReflectionTestUtils.setField(op,"successor",p.version());
        Object result=ReflectionTestUtils.invokeMethod(op,"execute");assertThat(result).isInstanceOf(Map.class);
        verify(sync).claimDue();verify(http).execute(p.version(),"CHUNKS",18,body);verify(sync).progress(claim,null);verify(sync,never()).fail(any(),any());
    }
}
