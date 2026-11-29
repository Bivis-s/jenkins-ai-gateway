package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.ArtifactStream;
import io.jgw.core.BuildInfo;
import io.jgw.core.CancellationToken;
import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.IndexedJob;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobIndex;
import io.jgw.core.JobItem;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.LastBuild;
import io.jgw.core.Limits;
import io.jgw.core.LogStream;
import io.jgw.core.MutationOutcome;
import io.jgw.core.MutationTracker;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.QueueItemState;
import io.jgw.core.SecretScanner;
import io.jgw.core.StageInfo;
import io.jgw.core.StageLog;
import io.jgw.core.TriggerOutcome;
import io.jgw.core.TriggerParameters;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The admin UI job browser: display settings, agent view, search, coverage, gate (decisions H1, H2). */
class JobBrowserTest {

    @TempDir
    Path dir;

    final FakePort port = new FakePort();
    final CountingGate gate = new CountingGate();
    final AtomicLong clock = new AtomicLong(1_000_000);
    PolicySnapshot snapshot = snapshot(1, Allowlist.of(List.of(AllowRule.of("team/**", true, true, false),
            AllowRule.exclude("team/secret"), AllowRule.of("top", true, false, false))));
    BatchStore store;
    JobBrowser browser;

    @BeforeEach
    void setUp() {
        store = new BatchStore(dir, new BatchTestSupport.Keys());
        browser = newBrowser(store);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private JobBrowser newBrowser(BatchStore s) {
        return new JobBrowser(port, () -> snapshot, p -> call(), s, () -> gate, clock::get);
    }

    static PolicySnapshot snapshot(long revision, Allowlist allowlist) {
        return new PolicySnapshot(revision, Set.of(), allowlist, Limits.defaults());
    }

    private static JenkinsCall call() {
        JenkinsEndpoint endpoint = new JenkinsEndpoint(URI.create("http://127.0.0.1:1/"), "gateway-test",
                "11aabbccddeeff00112233445566778899".toCharArray(), null, true);
        return new JenkinsCall(endpoint, Limits.defaults(), SecretScanner.none(), Instant.now().plusSeconds(30),
                new CancellationToken(), new MutationTracker());
    }

    static JobName n(String s) {
        return JobName.parse(s);
    }

    static JobItem folder(String name) {
        return new JobItem(n(name), null, JobKind.FOLDER, false, null, List.of());
    }

    static JobItem job(String name) {
        return new JobItem(n(name), null, JobKind.PIPELINE, false, new LastBuild(4, "SUCCESS", false, null), List.of());
    }

    /** Root: team (folder), top, blocked (file parameter), off (disabled). team: app, secret, sub (folder). */
    static final class FakePort implements JenkinsPort {
        final Map<Optional<JobName>, List<JobItem>> folders = new LinkedHashMap<>();
        final List<IndexedJob> index = new ArrayList<>();
        boolean indexTruncated;
        final AtomicInteger childrenCalls = new AtomicInteger();
        final AtomicInteger indexCalls = new AtomicInteger();
        final List<JobName> definitionCalls = new java.util.concurrent.CopyOnWriteArrayList<>();
        final Set<JobName> unreadable = new java.util.HashSet<>();

        FakePort() {
            folders.put(Optional.empty(), List.of(folder("team"), job("top"),
                    new JobItem(n("blocked"), null, JobKind.FREESTYLE, false, null,
                            List.of(new ParamDefinition("UPLOAD", ParamKind.FILE, null, null, null))),
                    new JobItem(n("off"), null, JobKind.FREESTYLE, true, null, List.of())));
            folders.put(Optional.of(n("team")), List.of(job("team/app"), job("team/secret"), folder("team/sub")));
            folders.put(Optional.of(n("team/sub")), List.of(job("team/sub/deep")));
            for (String s : List.of("team", "team/app", "team/secret", "team/sub", "team/sub/deep", "top", "blocked", "off")) {
                index.add(new IndexedJob(n(s), s.equals("team") || s.equals("team/sub") ? JobKind.FOLDER : JobKind.PIPELINE));
            }
        }

        @Override
        public List<JobItem> children(JenkinsCall c, Optional<JobName> folder) {
            childrenCalls.incrementAndGet();
            List<JobItem> items = folders.get(folder);
            if (items == null) {
                throw new GatewayException(ErrorCode.NOT_FOUND, "Folder not found.", "folder", null);
            }
            return items;
        }

        @Override
        public JobIndex index(JenkinsCall c) {
            indexCalls.incrementAndGet();
            return new JobIndex(List.copyOf(index), indexTruncated);
        }

        @Override
        public Optional<JobDefinition> definition(JenkinsCall c, JobName job) {
            definitionCalls.add(job);
            if (unreadable.contains(job)) {
                throw new GatewayException(ErrorCode.UPSTREAM_ERROR, "Jenkins answered with an error.", null, null);
            }
            return folders.values().stream().flatMap(List::stream).filter(i -> i.fullName().equals(job)).findFirst()
                    .map(i -> new JobDefinition(job, i.kind(), !i.kind().isContainer() && !i.disabled(), i.params()));
        }

        @Override
        public TriggerOutcome trigger(JenkinsCall c, JobName job, Map<String, String> values,
                                      Map<String, List<String>> constraintsOrNull, TriggerParameters.Mode mode,
                                      String fieldPrefix) {
            throw new UnsupportedOperationException();
        }

        @Override
        public QueueItemState queueItem(JenkinsCall c, long queueId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public OptionalInt buildByQueueId(JenkinsCall c, JobName job, long queueId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<BuildInfo> build(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<List<StageInfo>> stages(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Map<String, List<Long>> recentStageDurations(JenkinsCall c, JobName job, int completedRuns) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MutationOutcome cancelQueueItem(JenkinsCall c, long queueId, JobName expectedJob) {
            throw new UnsupportedOperationException();
        }

        @Override
        public MutationOutcome stopBuild(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<List<String>> artifacts(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ArtifactStream openArtifact(JenkinsCall c, JobName job, int number, String relativePath) {
            throw new UnsupportedOperationException();
        }

        @Override
        public LogStream openConsole(JenkinsCall c, JobName job, int number) {
            throw new UnsupportedOperationException();
        }

        @Override
        public StageLog stageLog(JenkinsCall c, JobName job, int number, String nodeId, int maxBytes) {
            throw new UnsupportedOperationException();
        }
    }

    /** Counts slots; refuses when {@code refuse} is set. */
    static final class CountingGate implements ConcurrencyGate {
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger acquired = new AtomicInteger();
        volatile boolean refuse;
        volatile Duration lastWait;

        @Override
        public Slot acquire(boolean download, Limits limits, Duration maxWait) {
            lastWait = maxWait;
            if (refuse) {
                throw new GatewayException(ErrorCode.RATE_LIMITED, "Too many concurrent operations (limit 4).", null, null);
            }
            active.incrementAndGet();
            acquired.incrementAndGet();
            return active::decrementAndGet;
        }
    }

    private static List<String> names(JobBrowser.FolderView v) {
        return v.rows().stream().map(r -> r.item().fullName().fullName()).toList();
    }

    // ------------------------------------------------------------------------------- folder level

    @Test
    void rootListsEveryItemWithBadgesAndRunAbility() {
        JobBrowser.FolderView v = browser.folder(Optional.empty(), false);
        assertThat(names(v)).containsExactly("team", "top", "blocked", "off");
        assertThat(v.breadcrumbs()).extracting(JobBrowser.Crumb::label).containsExactly("Jenkins");
        JobBrowser.Row team = v.rows().get(0);
        assertThat(team.badge()).as("folders carry no badge").isNull();
        assertThat(team.ability().kind()).isEqualTo(RunAbility.Kind.NOT_A_JOB);
        JobBrowser.Row top = v.rows().get(1);
        assertThat(top.badge().text()).isEqualTo("R");
        assertThat(top.badge().tooltip()).isEqualTo("top");
        assertThat(top.ability().launchable()).isTrue();
        JobBrowser.Row blocked = v.rows().get(2);
        assertThat(blocked.badge().text()).isEqualTo(AgentAccess.NO_ACCESS);
        assertThat(blocked.badge().tooltip()).isEqualTo(AgentAccess.NO_RULE);
        assertThat(blocked.ability().kind()).isEqualTo(RunAbility.Kind.BLOCKED);
        assertThat(v.rows().get(3).ability().kind()).isEqualTo(RunAbility.Kind.DISABLED_WARN);
        assertThat(v.hiddenByDisplay()).isZero();
        assertThat(v.storeNotice()).isNull();
        assertThat(v.truncated()).isFalse();
    }

    @Test
    void folderBadgesFollowTheDecidingRuleIncludingExclusions() {
        JobBrowser.FolderView v = browser.folder(Optional.of(n("team")), false);
        assertThat(names(v)).containsExactly("team/app", "team/secret", "team/sub");
        assertThat(v.rows().get(0).badge()).isEqualTo(new AgentAccess.Badge("RT", "team/**"));
        assertThat(v.rows().get(1).badge()).isEqualTo(new AgentAccess.Badge(AgentAccess.NO_ACCESS, "team/secret"));
        assertThat(v.breadcrumbs()).extracting(JobBrowser.Crumb::label).containsExactly("Jenkins", "team");
        assertThat(v.breadcrumbs().get(1).folder()).contains(n("team"));
    }

    @Test
    void aHiddenFolderHidesItsSubtreeButShowsItsContentWhenOpened() {
        store.saveDisplay(Map.of("team", true, "off", true), null);
        JobBrowser.FolderView root = browser.folder(Optional.empty(), false);
        assertThat(names(root)).containsExactly("top", "blocked");
        assertThat(root.hiddenByDisplay()).isEqualTo(2);
        JobBrowser.FolderView team = browser.folder(Optional.of(n("team")), false);
        assertThat(team.folderHidden()).isTrue();
        assertThat(names(team)).containsExactly("team/app", "team/secret", "team/sub");
        // the subtree is hidden in search results
        assertThat(browser.search("app", false).rows()).isEmpty();
        assertThat(browser.search("top", false).rows()).hasSize(1);
        // an explicit "shown" entry below a hidden folder does not bring the item back in search
        store.saveDisplay(Map.of("team/app", false), null);
        assertThat(browser.search("app", false).rows()).isEmpty();
    }

    @Test
    void displaySettingsNeverChangeAgentAccess() {
        store.saveDisplay(Map.of("team", true), null);
        JobBrowser.FolderView team = browser.folder(Optional.of(n("team")), false);
        assertThat(team.rows().get(0).badge().text()).isEqualTo("RT");
        assertThat(snapshot.allowlist().allows(n("team/app"), io.jgw.core.Permission.TRIGGER)).isTrue();
    }

    @Test
    void theHomeFolderOpensByDefaultAndAMissingOneFallsBackToTheRoot() {
        store.saveDisplay(Map.of(), "team");
        JobBrowser.FolderView home = browser.folder(Optional.empty(), false);
        assertThat(home.folder()).contains(n("team"));
        assertThat(home.notice()).isNull();
        assertThat(names(browser.root(false))).contains("team", "top");

        store.saveDisplay(Map.of(), "gone/away");
        JobBrowser.FolderView fallback = browser.folder(Optional.empty(), false);
        assertThat(fallback.folder()).isEmpty();
        assertThat(fallback.notice()).contains("gone/away").contains("Settings → Job display");
        assertThat(names(fallback)).contains("team");
        // an explicitly requested folder that does not exist is an error, not a fallback
        GatewayException e = catchThrowableOfType(GatewayException.class,
                () -> browser.folder(Optional.of(n("gone/away")), false));
        assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void viewAsAgentShowsOnlyWhatTheAgentSees() {
        JobBrowser.FolderView root = browser.folder(Optional.empty(), true);
        assertThat(names(root)).containsExactly("team", "top");
        assertThat(root.hiddenFromAgent()).isEqualTo(2);
        assertThat(root.asAgent()).isTrue();
        JobBrowser.FolderView team = browser.folder(Optional.of(n("team")), true);
        assertThat(names(team)).containsExactly("team/app", "team/sub");
        assertThat(team.hiddenFromAgent()).isEqualTo(1);
        // a folder the agent cannot see lists nothing as agent
        snapshot = snapshot(2, Allowlist.of(List.of(AllowRule.of("top", true, false, false))));
        JobBrowser.FolderView hidden = browser.folder(Optional.of(n("team")), true);
        assertThat(hidden.folderHiddenFromAgent()).isTrue();
        assertThat(hidden.rows()).isEmpty();
        assertThat(browser.search("team", true).rows()).isEmpty();
        assertThat(browser.search("team", false).rows()).isNotEmpty();
    }

    @Test
    void anUnavailableStoreShowsEverythingWithItsMessage() throws IOException {
        store.close();
        Path broken = dir.resolve("broken");
        Files.createDirectories(broken);
        Files.writeString(broken.resolve(BatchDatabase.FILE_NAME), "not a database");
        BatchStore bad = new BatchStore(broken, new BatchTestSupport.Keys());
        try {
            JobBrowser b = newBrowser(bad);
            JobBrowser.FolderView v = b.folder(Optional.empty(), false);
            assertThat(names(v)).containsExactly("team", "top", "blocked", "off");
            assertThat(v.storeNotice()).contains("Batch storage is unavailable").contains("not applied");
            assertThat(b.search("app", false).storeNotice()).isNotNull();
            assertThatThrownBy(() -> b.displayTree(Optional.empty(), "")).isInstanceOf(BatchStoreUnavailableException.class);
            assertThatThrownBy(() -> b.saveDisplay(Map.of("top", false), Optional.empty()))
                    .isInstanceOf(BatchStoreUnavailableException.class);
        } finally {
            bad.close();
            store = new BatchStore(dir, new BatchTestSupport.Keys());
        }
    }

    @Test
    void aFullFolderIsMarkedTruncated() {
        List<JobItem> many = IntStream.range(0, JobBrowser.FOLDER_LIMIT).mapToObj(i -> job("job-" + i)).toList();
        port.folders.put(Optional.empty(), many);
        assertThat(browser.folder(Optional.empty(), false).truncated()).isTrue();
    }

    // ------------------------------------------------------------------------------- gate

    @Test
    void everyReadHoldsOneGateSlotAndReleasesIt() {
        browser.folder(Optional.empty(), false);
        browser.search("a", false);
        // folder level, index, and one slot for the definitions of the matching jobs
        assertThat(gate.acquired.get()).isEqualTo(3);
        assertThat(gate.active.get()).isZero();
        assertThat(gate.lastWait).isEqualTo(Duration.ofSeconds(JobBrowser.GATE_WAIT_SECONDS));
    }

    @Test
    void whenTheGateRefusesJenkinsIsNotCalled() {
        gate.refuse = true;
        GatewayException e = catchThrowableOfType(GatewayException.class, () -> browser.folder(Optional.empty(), false));
        assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(catchThrowableOfType(GatewayException.class, () -> browser.search("a", false)).code())
                .isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(port.childrenCalls.get()).isZero();
        assertThat(port.indexCalls.get()).isZero();
    }

    // ------------------------------------------------------------------------------- search and index cache

    @Test
    void searchIsCaseInsensitiveBoundedAndNormalized() {
        assertThat(browser.search("APP", false).rows()).extracting(r -> r.item().fullName().fullName())
                .containsExactly("team/app");
        assertThat(browser.search("  ", false).rows()).isEmpty();
        assertThat(JobBrowser.normalizeQuery(" a\u0000b‮c ")).isEqualTo("abc");
        assertThat(JobBrowser.normalizeQuery("x".repeat(500))).hasSize(JobBrowser.MAX_QUERY_LENGTH);
        IntStream.range(0, 250).forEach(i -> port.index.add(new IndexedJob(n("bulk-" + i), JobKind.FREESTYLE)));
        browser.clearCache();
        JobBrowser.SearchResult many = browser.search("bulk", false);
        assertThat(many.rows()).hasSize(JobBrowser.MAX_SEARCH_RESULTS);
        assertThat(many.more()).isTrue();
        JobBrowser.IndexedRow row = many.rows().getFirst();
        assertThat(row.parent()).isEmpty();
        assertThat(browser.search("deep", false).rows().getFirst().parent()).contains(n("team/sub"));
    }

    @Test
    void searchRowsCarryTheRunAbilityOfTheCurrentDefinition() {
        JobBrowser.SearchResult r = browser.search("o", false);
        Map<String, JobBrowser.IndexedRow> rows = new LinkedHashMap<>();
        r.rows().forEach(row -> rows.put(row.item().fullName().fullName(), row));
        assertThat(rows.get("blocked").ability().kind()).isEqualTo(RunAbility.Kind.BLOCKED);
        assertThat(rows.get("blocked").ability().reason()).contains("UPLOAD (file)");
        assertThat(rows.get("blocked").ability().launchable()).isFalse();
        assertThat(rows.get("blocked").ability().shownDisabled()).isTrue();
        assertThat(rows.get("off").ability().kind()).isEqualTo(RunAbility.Kind.DISABLED_WARN);
        assertThat(rows.get("off").ability().launchable()).isTrue();
        assertThat(rows.get("top").ability().kind()).isEqualTo(RunAbility.Kind.RUNNABLE);
        assertThat(browser.search("team", false).rows().getFirst().ability().kind())
                .as("folders get no buttons").isEqualTo(RunAbility.Kind.NOT_A_JOB);
    }

    @Test
    void anUnreadableOrUncheckedDefinitionNeverEnablesTheButtons() {
        port.folders.put(Optional.of(n("team")), List.of(folder("team/sub")));   // team/app, team/secret now unknown
        JobBrowser.SearchResult gone = browser.search("team/secret", false);
        assertThat(gone.rows().getFirst().ability().kind()).isEqualTo(RunAbility.Kind.UNCHECKED);
        assertThat(gone.rows().getFirst().ability().reason()).isEqualTo(RunAbility.NOT_FOUND_TEXT);

        port.folders.put(Optional.of(n("team")), List.of(job("team/app"), job("team/secret"), folder("team/sub")));
        port.unreadable.add(n("team/app"));
        port.definitionCalls.clear();
        JobBrowser.SearchResult failed = browser.search("team/", false);
        Map<String, RunAbility> abilities = new LinkedHashMap<>();
        failed.rows().forEach(row -> abilities.put(row.item().fullName().fullName(), row.ability()));
        assertThat(abilities.get("team/app").kind()).isEqualTo(RunAbility.Kind.UNCHECKED);
        assertThat(abilities.get("team/app").reason()).isEqualTo(RunAbility.UNREADABLE_TEXT);
        assertThat(abilities.get("team/secret").kind()).as("reads stop at the first failure")
                .isEqualTo(RunAbility.Kind.UNCHECKED);
        assertThat(abilities.values()).noneMatch(RunAbility::launchable);
        assertThat(port.definitionCalls).containsExactly(n("team/app"));

        // no slot for the definitions: the search still answers, every button disabled
        port.unreadable.clear();
        browser.search("x", false); // warm the index cache
        gate.refuse = true;
        JobBrowser.SearchResult refused = browser.search("top", false);
        assertThat(refused.rows()).hasSize(1);
        assertThat(refused.rows().getFirst().ability().kind()).isEqualTo(RunAbility.Kind.UNCHECKED);
    }

    @Test
    void searchReadsABoundedNumberOfDefinitionsInOneGateSlot() {
        IntStream.range(0, 60).forEach(i -> port.index.add(new IndexedJob(n("bulk-" + i), JobKind.FREESTYLE)));
        List<JobItem> root = new ArrayList<>(port.folders.get(Optional.empty()));
        IntStream.range(0, 60).forEach(i -> root.add(job("bulk-" + i)));
        port.folders.put(Optional.empty(), root);
        browser.clearCache();
        int before = gate.acquired.get();
        JobBrowser.SearchResult r = browser.search("bulk", false);
        assertThat(gate.acquired.get() - before).as("index + definitions").isEqualTo(2);
        assertThat(gate.active.get()).isZero();
        assertThat(port.definitionCalls).hasSize(JobBrowser.SEARCH_DEFINITION_READS);
        assertThat(r.rows()).hasSize(60);
        assertThat(r.rows().subList(0, JobBrowser.SEARCH_DEFINITION_READS))
                .allMatch(row -> row.ability().kind() == RunAbility.Kind.RUNNABLE);
        assertThat(r.rows().subList(JobBrowser.SEARCH_DEFINITION_READS, 60))
                .allMatch(row -> row.ability().kind() == RunAbility.Kind.UNCHECKED
                        && row.ability().reason().equals(JobBrowser.NOT_CHECKED_TEXT));
    }

    @Test
    void theIndexIsCachedPerRevisionForAMinuteAndDroppedOnLock() {
        browser.search("a", false);
        browser.search("b", false);
        browser.ruleCoverage();
        assertThat(port.indexCalls.get()).isEqualTo(1);
        clock.addAndGet(JobBrowser.INDEX_TTL_SECONDS * 1000L);
        browser.search("a", false);
        assertThat(port.indexCalls.get()).isEqualTo(2);
        snapshot = snapshot(snapshot.revision() + 1, snapshot.allowlist());
        browser.search("a", false);
        assertThat(port.indexCalls.get()).isEqualTo(3);
        browser.onLock();
        browser.search("a", false);
        assertThat(port.indexCalls.get()).isEqualTo(4);
    }

    // ------------------------------------------------------------------------------- Job display

    @Test
    void displayTreeListsOneLevelWithSettingsAndForgottenNames() {
        store.saveDisplay(Map.of("team", true, "removed/job", true), "team/sub");
        JobBrowser.DisplayTree root = browser.displayTree(Optional.empty(), "");
        assertThat(root.rows()).extracting(r -> r.item().fullName().fullName())
                .containsExactly("team", "top", "blocked", "off");
        assertThat(root.rows().get(0).hidden()).isTrue();
        assertThat(root.missing()).containsExactly("removed/job");
        assertThat(root.home()).contains(n("team/sub"));
        JobBrowser.DisplayTree team = browser.displayTree(Optional.of(n("team")), null);
        assertThat(team.rows()).allMatch(r -> r.hiddenBy().equals(Optional.of(n("team"))));
        assertThat(team.rows().stream().filter(JobBrowser.DisplayRow::home).toList()).hasSize(1);
        assertThat(team.breadcrumbs()).hasSize(2);
        JobBrowser.DisplayTree search = browser.displayTree(Optional.of(n("team")), "DEEP");
        assertThat(search.rows()).extracting(r -> r.item().fullName().fullName()).containsExactly("team/sub/deep");
        assertThat(search.folder()).isEmpty();
        // with a truncated index, missing names cannot be told apart from unlisted ones
        port.indexTruncated = true;
        browser.clearCache();
        assertThat(browser.displayTree(Optional.empty(), "").missing()).isEmpty();
    }

    @Test
    void savingStoresUntickedItemsAsHiddenAndKeepsTheDefaultImplicit() {
        store.saveDisplay(Map.of("off", true), "team");
        Map<String, Boolean> form = new LinkedHashMap<>();
        form.put("team", true);
        form.put("top", false);
        form.put("blocked", true);
        form.put("off", true);
        browser.saveDisplay(form, Optional.empty());
        DisplaySettings s = store.displaySettings();
        assertThat(s.hidden()).containsOnly(Map.entry("top", true), Map.entry("off", false));
        assertThat(s.homeFolder()).as("kept").contains(n("team"));
        browser.saveDisplay(Map.of(), Optional.of(""));
        assertThat(store.displaySettings().homeFolder()).isEmpty();
        browser.saveDisplay(Map.of(), Optional.of("team/sub"));
        assertThat(store.displaySettings().homeFolder()).contains(n("team/sub"));
        assertThat(browser.forgetDisplay("top")).isTrue();
        assertThat(store.displaySettings().hidden()).doesNotContainKey("top");
    }

    @Test
    void savingRefusesInvalidNamesAndChangesNothing() {
        store.saveDisplay(Map.of("off", true), null);
        for (String bad : List.of("../etc", "a//b", "", "a/./b")) {
            GatewayException e = catchThrowableOfType(GatewayException.class,
                    () -> browser.saveDisplay(Map.of("top", false, bad, false), Optional.empty()));
            assertThat(e).as(bad).isNotNull();
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
        }
        assertThat(catchThrowableOfType(GatewayException.class,
                () -> browser.saveDisplay(Map.of(), Optional.of("bad;;name/..")))).isNotNull();
        assertThat(store.displaySettings().hidden()).containsOnly(Map.entry("off", true));
    }

    // ------------------------------------------------------------------------------- coverage

    @Test
    void ruleCoverageCountsTheItemsEachRuleDecides() {
        snapshot = snapshot(5, Allowlist.of(List.of(AllowRule.of("team/**", true, false, false),
                AllowRule.exclude("team/secret"), AllowRule.of("typo/**", true, false, false))));
        JobBrowser.RuleCoverage c = browser.ruleCoverage();
        assertThat(c.counts()).containsExactly(Map.entry("team/**", 3), Map.entry("team/secret", 1),
                Map.entry("typo/**", 0));
        assertThat(c.truncated()).isFalse();
    }
}
