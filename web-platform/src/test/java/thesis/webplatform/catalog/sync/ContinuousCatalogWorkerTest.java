package thesis.webplatform.catalog.sync;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import thesis.webplatform.pricing.*;
import tools.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ContinuousCatalogWorkerTest {
    @Test void aDueRateIsAcceptedBeforeStagingAndFreezingItsGeneration() {
        var fx = mock(FxSnapshotService.class);
        var http = mock(FxHttpClient.class);
        var freeze = mock(CatalogFreezeService.class);
        var jdbc = mock(JdbcTemplate.class);
        var clock = Clock.fixed(Instant.parse("2026-11-06T10:00:00Z"), ZoneOffset.UTC);
        var claim = new FxSnapshotService.Claim("owner", 1);
        var fetched = mock(FxResponseParser.Fetched.class);
        var generation = "6bf4946e-87ed-4efb-90c9-abc622b2e639";
        when(fx.claimDue()).thenReturn(Optional.of(claim));
        when(http.fetch()).thenReturn(fetched);
        when(fx.accept(claim, fetched)).thenReturn(true);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<LocalDateTime>>any()))
                .thenReturn(List.of(LocalDateTime.parse("2026-11-06T00:00:00")));
        when(jdbc.queryForList(anyString(), eq(String.class))).thenReturn(List.of(generation));
        when(freeze.freeze(generation))
                .thenReturn(new CatalogFreezeService.Receipt(generation, "j", "h", 1, 1, 1, 1, "FROZEN"));

        worker(fx, http, freeze, jdbc, clock).poll();

        var steps = inOrder(fx, http, freeze);
        steps.verify(fx).claimDue();
        steps.verify(http).fetch();
        steps.verify(fx).accept(claim, fetched);
        steps.verify(fx).stageLatest();
        steps.verify(freeze).freeze(generation);
    }

    @Test void notDueDoesNotFetchAndCrashStageStillResumesFreeze(){
        var fx=mock(FxSnapshotService.class);var http=mock(FxHttpClient.class);var freeze=mock(CatalogFreezeService.class);var jdbc=mock(JdbcTemplate.class);
        when(fx.claimDue()).thenReturn(Optional.empty());
        when(jdbc.queryForList(anyString(),eq(String.class))).thenReturn(List.of("6bf4946e-87ed-4efb-90c9-abc622b2e639"));
        when(freeze.freeze(anyString())).thenReturn(new CatalogFreezeService.Receipt("v","j","h",15718,37,1334,1,"REUSED_FROZEN_BYTES"));
        worker(fx,http,freeze,jdbc,Clock.systemUTC()).poll();
        verifyNoInteractions(http);verify(freeze).freeze("6bf4946e-87ed-4efb-90c9-abc622b2e639");
    }
    @Test void providerFailureIsRecordedWithoutDestroyingOldPublication(){
        var fx=mock(FxSnapshotService.class);var http=mock(FxHttpClient.class);var freeze=mock(CatalogFreezeService.class);var jdbc=mock(JdbcTemplate.class);
        var claim=new FxSnapshotService.Claim("owner",1);when(fx.claimDue()).thenReturn(Optional.of(claim));when(http.fetch()).thenThrow(new FxException("FX_NETWORK_FAILURE"));
        worker(fx,http,freeze,jdbc,Clock.systemUTC()).poll();
        verify(fx).fail(claim,"FX_NETWORK_FAILURE");verify(fx,never()).accept(any(),any());verifyNoInteractions(freeze);
    }

    @Test void verifiesRemoteFailureAndActiveIdentityBeforeSuperseding() {
        var fx = mock(FxSnapshotService.class);
        var expired = mock(ExpiredFxCatalogJobs.class);
        var ai = mock(CatalogSyncHttpClient.class);
        var job = new ExpiredFxCatalogJobs.Candidate(3, 4, 5, 6, 7,
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), "b".repeat(64),
                UUID.randomUUID().toString(), "a".repeat(64), LocalDateTime.now(ZoneOffset.UTC));
        var json = new ObjectMapper();
        var status = json.createObjectNode().put("version", job.version()).put("job_id", job.job())
                .put("manifest_sha256", job.manifest()).put("state", "FAILED");
        var active = json.createObjectNode().put("state", "ACTIVE").put("revision", 10)
                .put("active_version", job.activeVersion()).put("manifest_sha256", job.activeManifest())
                .putNull("fx_snapshot_id");
        active.putObject("proof").put("version", job.activeVersion()).put("manifest_sha256", job.activeManifest())
                .putObject("pricing").putNull("fx_snapshot_id");
        when(expired.candidate()).thenReturn(Optional.of(job));
        when(ai.execute(eq(job.version()), eq("STATUS"), eq(0), isNull())).thenReturn(status);
        when(ai.execute(anyString(), eq("ACTIVE"), eq(0), isNull())).thenReturn(active);
        var worker = new ContinuousCatalogWorker(fx, mock(FxHttpClient.class), mock(CatalogFreezeService.class),
                mock(JdbcTemplate.class), Clock.systemUTC(), expired, Optional.of(ai));

        worker.poll();
        var ordered = inOrder(ai, expired);
        ordered.verify(ai).execute(eq(job.version()), eq("STATUS"), eq(0), isNull());
        ordered.verify(ai).execute(anyString(), eq("ACTIVE"), eq(0), isNull());
        ordered.verify(expired).supersede(job);

        clearInvocations(expired);
        var other = UUID.randomUUID().toString();
        active.put("active_version", other);
        ((tools.jackson.databind.node.ObjectNode) active.path("proof")).put("version", other);
        worker.poll();
        verify(expired, never()).supersede(any());
    }

    private ContinuousCatalogWorker worker(FxSnapshotService fx, FxHttpClient http, CatalogFreezeService freeze,
                                          JdbcTemplate jdbc, Clock clock) {
        return new ContinuousCatalogWorker(fx, http, freeze, jdbc, clock, mock(ExpiredFxCatalogJobs.class),
                Optional.empty());
    }
}
