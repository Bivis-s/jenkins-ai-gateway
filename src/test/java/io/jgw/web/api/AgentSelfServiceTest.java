package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.batch.DelayDefaults;
import io.jgw.core.AgentPrincipal;
import io.jgw.core.Allowlist;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationResult;
import io.jgw.core.ParamValidator;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.ValidatedParams;
import io.jgw.history.JournalAvailability;
import io.jgw.history.JournalDetails;
import io.jgw.history.JournalFacets;
import io.jgw.history.JournalFilter;
import io.jgw.history.JournalLossStats;
import io.jgw.history.JournalPage;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** {@link AgentSelfService#journal}: the filter it asks for, the fields it returns, and the defense-in-depth row check. */
class AgentSelfServiceTest {

    private static final Instant CREATED = Instant.parse("2026-11-01T10:00:00Z");
    private static final AgentPrincipal ME = new AgentPrincipal("ci-agent", "t1", CREATED, null);

    /** Records the filter and returns the given rows. */
    private static final class StubJournal implements JournalQueryService {
        final List<JournalFilter> filters = new ArrayList<>();
        final List<int[]> pages = new ArrayList<>();
        List<JournalRow> rows = List.of();
        boolean hasMore;
        JournalAvailability availability = JournalAvailability.AVAILABLE;

        @Override
        public JournalPage search(JournalFilter filter, int limit, int offset) {
            filters.add(filter);
            pages.add(new int[]{limit, offset});
            return availability == JournalAvailability.AVAILABLE
                    ? new JournalPage(availability, rows, offset, limit, hasMore)
                    : new JournalPage(availability, List.of(), offset, limit, false);
        }

        @Override
        public JournalDetails details(long id) {
            throw new AssertionError("me.journal must never read encrypted details");
        }

        @Override
        public JournalFacets facets() {
            throw new AssertionError();
        }

        @Override
        public JournalAvailability availability() {
            return availability;
        }

        @Override
        public JournalLossStats lossStats() {
            throw new AssertionError();
        }

        @Override
        public io.jgw.history.JournalUsage usage() {
            throw new AssertionError();
        }

        @Override
        public io.jgw.history.JournalExportResult export(JournalFilter filter, io.jgw.history.JournalExportFormat format,
                                                         java.io.OutputStream out) {
            throw new AssertionError("me.journal must never export the journal");
        }

        @Override
        public void retentionSettingsChanged() {
            throw new AssertionError();
        }
    }

    private static ValidatedParams params(Map<String, String> q) {
        Map<String, List<String>> query = new java.util.LinkedHashMap<>();
        q.forEach((k, v) -> query.put(k, List.of(v)));
        return ParamValidator.validateQuery(OperationCatalog.get("me.journal"), query);
    }

    private static JournalRow row(long id, String source, String op, String status) {
        return new JournalRow(id, CREATED.plusSeconds(id), "req-" + id, source, op, "team/app", "7", status, 12,
                status.equals("OK") ? null : "refused", JournalRow.DetailsState.ENCRYPTED);
    }

    @Test
    void filtersByOwnSourceTokenCreationOperationAndStatus() {
        StubJournal j = new StubJournal();
        AgentSelfService s = new AgentSelfService(() -> j, new OperationLimiter());
        s.journal(params(Map.of("operation", "builds.trigger", "status", "FORBIDDEN", "limit", "10", "offset", "20")),
                Limits.defaults(), ME);
        JournalFilter f = j.filters.getFirst();
        assertThat(f.source()).isEqualTo("agent:ci-agent");
        assertThat(f.from()).isEqualTo(CREATED);
        assertThat(f.to()).isNull();
        assertThat(f.operation()).isEqualTo("builds.trigger");
        assertThat(f.status()).isEqualTo("FORBIDDEN");
        assertThat(f.job()).isNull();
        assertThat(j.pages.getFirst()).containsExactly(10, 20);
    }

    @Test
    void limitIsLoweredToTheAdministratorsPageSize() {
        StubJournal j = new StubJournal();
        AgentSelfService s = new AgentSelfService(() -> j, new OperationLimiter());
        Limits small = new Limits(Limits.DEFAULT_CONNECT_TIMEOUT_SECONDS, Limits.DEFAULT_OPERATION_TIMEOUT_SECONDS,
                Limits.DEFAULT_TRIGGERS_PER_HOUR, Limits.DEFAULT_STOPS_PER_HOUR, Limits.DEFAULT_MAX_CONCURRENT_OPERATIONS,
                Limits.DEFAULT_MAX_CONCURRENT_DOWNLOADS, Limits.DEFAULT_LOG_CHUNK_BYTES, Limits.DEFAULT_LOG_SCAN_BYTES,
                Limits.DEFAULT_ARTIFACT_MAX_BYTES, Limits.DEFAULT_ARTIFACT_DOWNLOAD_TIMEOUT_SECONDS, 7);
        s.journal(params(Map.of("limit", "200")), small, ME);
        assertThat(j.pages.getFirst()[0]).isEqualTo(7);
    }

    @Test
    void returnsOnlyListedFieldsAndNeverAnotherSourcesRow() {
        StubJournal j = new StubJournal();
        j.rows = List.of(row(3, "agent:ci-agent", "builds.trigger", "OK"), row(2, "agent:other", "jobs.get", "OK"),
                row(1, "ui", "admin.unlock", "UNAUTHORIZED"), row(0, "agent:ci-agent", "jobs.get", "FORBIDDEN"));
        j.hasMore = true;
        AgentSelfService s = new AgentSelfService(() -> j, new OperationLimiter());
        OperationResult.JsonResult r = s.journal(params(Map.of("limit", "4")), Limits.defaults(), ME);
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) r.result();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> entries = (List<Map<String, Object>>) result.get("entries");
        assertThat(result.get("available")).isEqualTo(true);
        assertThat(entries).hasSize(2);
        assertThat(entries).extracting(e -> e.get("requestId")).containsExactly("req-3", "req-0");
        assertThat(entries.getFirst().keySet()).containsExactly("time", "requestId", "operation", "job", "build", "status",
                "durationMs", "error");
        assertThat(entries.get(1)).containsEntry("status", "FORBIDDEN").containsEntry("error", "refused");
        assertThat(r.pagination().nextOffset()).isEqualTo(4);
        assertThat(r.pagination().total()).isNull();
    }

    @Test
    void unavailableJournalIsReportedNotThrown() {
        StubJournal j = new StubJournal();
        j.availability = JournalAvailability.UNAVAILABLE;
        AgentSelfService s = new AgentSelfService(() -> j, new OperationLimiter());
        OperationResult.JsonResult r = s.journal(params(Map.of()), Limits.defaults(), ME);
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) r.result();
        assertThat(result.get("available")).isEqualTo(false);
        assertThat((List<?>) result.get("entries")).isEmpty();
        assertThat(r.pagination().nextOffset()).isNull();
    }

    @Test
    void aPrincipalWithoutCreationTimeIsNotLimitedInTime() {
        StubJournal j = new StubJournal();
        new AgentSelfService(() -> j, new OperationLimiter()).journal(params(Map.of()), Limits.defaults(),
                new AgentPrincipal("x", "t9"));
        assertThat(j.filters.getFirst().from()).isNull();
        assertThat(j.filters.getFirst().source()).isEqualTo("agent:x");
    }

    // ------------------------------------------------------------------------------- me.get: batchDelay

    @SuppressWarnings("unchecked")
    private static Map<String, Object> batchDelay(AgentSelfService s) {
        PolicySnapshot snapshot = new PolicySnapshot(1, Set.of("me.get"), Allowlist.of(List.of()), Limits.defaults());
        return (Map<String, Object>) s.me(snapshot, ME).get("batchDelay");
    }

    @Test
    void meShowsTheBuiltInDelayRecommendationWithoutBatchSettings() {
        assertThat(batchDelay(new AgentSelfService(() -> null, new OperationLimiter())))
                .containsExactly(Map.entry("recommendedFromRuns", (Object) DelayDefaults.DEFAULT.thresholdRuns()),
                        Map.entry("recommendedSeconds", (Object) DelayDefaults.DEFAULT.delaySeconds()));
        assertThat(DelayDefaults.DEFAULT).isEqualTo(new DelayDefaults(10, 60));
    }

    @Test
    void meShowsTheAdministratorsDelayRecommendation() {
        AgentSelfService s = new AgentSelfService(() -> null, new OperationLimiter(), () -> new DelayDefaults(25, 90));
        assertThat(batchDelay(s)).containsExactly(Map.entry("recommendedFromRuns", (Object) 25),
                Map.entry("recommendedSeconds", (Object) 90));
    }

    /** The recommendation is display data: when it cannot be read, me.get still answers, with the built-in values. */
    @Test
    void anUnreadableDelayRecommendationFallsBackToTheDefaults() {
        AgentSelfService failing = new AgentSelfService(() -> null, new OperationLimiter(), () -> {
            throw new IllegalStateException("batches.db unavailable");
        });
        AgentSelfService missing = new AgentSelfService(() -> null, new OperationLimiter(), () -> null);
        for (AgentSelfService s : List.of(failing, missing)) {
            assertThat(batchDelay(s)).containsExactly(Map.entry("recommendedFromRuns", (Object) 10),
                    Map.entry("recommendedSeconds", (Object) 60));
        }
    }
}
