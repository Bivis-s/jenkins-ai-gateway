package io.jgw.batch;

import static io.jgw.batch.BatchTestSupport.T0;
import static io.jgw.batch.BatchTestSupport.launched;
import static io.jgw.batch.BatchTestSupport.run;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import io.jgw.core.PolicySnapshot;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * Templates: named job lists without values, never edited (a clone is a new template and leaves its source alone),
 * bounded (name 120, description 1000, the batch run limit, 500 templates), journaled, and deleted without touching
 * the batches launched from them. The agent's view of a template uses the same allowlist code as its requests.
 */
class TemplateServiceTest {

    @TempDir
    Path dir;

    final List<JournalEntry> journal = new CopyOnWriteArrayList<>();
    final Map<JobName, Optional<JobDefinition>> jenkins = new HashMap<>();
    final List<List<JobName>> jenkinsReads = new CopyOnWriteArrayList<>();
    final AtomicReference<PolicySnapshot> snapshot = new AtomicReference<>(snapshot(Allowlist.empty(), Set.of(), 15));
    BatchStore store;
    TemplateService templates;

    static final JobName APP = JobName.parse("team/app");
    static final JobName LIB = JobName.parse("team/lib");

    @BeforeEach
    void setUp() {
        store = new BatchStore(dir, new BatchTestSupport.Keys());
        templates = service(store);
    }

    private TemplateService service(BatchStore store) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("sink", (BatchJournal.Sink) journal::add));
        return new TemplateService(store, jobs -> {
            jenkinsReads.add(jobs);
            Map<JobName, Optional<JobDefinition>> out = new HashMap<>();
            jobs.forEach(j -> out.put(j, jenkins.getOrDefault(j, Optional.empty())));
            return out;
        }, snapshot::get, new BatchJournal(store, beans.getBeanProvider(BatchJournal.Sink.class)),
                Clock.fixed(T0, ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    static PolicySnapshot snapshot(Allowlist allowlist, Set<String> ops, int maxBatchRuns) {
        Limits d = Limits.defaults();
        Limits limits = new Limits(d.connectTimeoutSeconds(), d.operationTimeoutSeconds(), d.triggersPerHour(),
                d.stopsPerHour(), d.maxConcurrentOperations(), d.maxConcurrentDownloads(), d.logChunkBytes(),
                d.logScanBytes(), d.artifactMaxBytes(), d.artifactDownloadTimeoutSeconds(), d.pageSize(), maxBatchRuns,
                d.draftsPerToken(), d.archiveMaxBytes(), d.archiveDownloadTimeoutSeconds());
        return new PolicySnapshot(1, ops, allowlist, limits);
    }

    private static Consumer<Throwable> code(ErrorCode code, String field) {
        return e -> {
            assertThat(e).isInstanceOf(GatewayException.class);
            assertThat(((GatewayException) e).code()).isEqualTo(code);
            assertThat(((GatewayException) e).field()).isEqualTo(field);
        };
    }

    private static TemplateService.Draft draft(String name, String description, JobName... jobs) {
        return new TemplateService.Draft(name, description, List.of(jobs), null, null);
    }

    private static JobDefinition def(JobName job, JobKind kind, boolean buildable, ParamDefinition... params) {
        return new JobDefinition(job, kind, buildable, List.of(params));
    }

    // ------------------------------------------------------------------------------- create

    @Test
    void aTemplateKeepsItsJobsWithRepeatsAndIsJournaledWithoutValues() {
        TemplateRecord t = templates.create(draft("  Release set  ", "Line one\r\nline two\u0007 ", APP, LIB, APP));
        assertThat(t.name()).isEqualTo("Release set");
        assertThat(t.description()).isEqualTo("Line one\nline two");
        assertThat(t.jobs()).containsExactly(APP, LIB, APP);
        assertThat(t.clonedFrom()).isNull();
        assertThat(t.created()).isEqualTo(T0);
        assertThat(store.template(t.id())).contains(t);

        assertThat(journal).singleElement().satisfies(e -> {
            assertThat(e.operation()).isEqualTo(BatchJournal.TEMPLATE_CREATE);
            assertThat(e.source()).isEqualTo(BatchStore.UI_SOURCE);
            assertThat(e.job()).isEqualTo("Release set");
            assertThat(e.batch()).isNull();
            assertThat(e.sensitive().document()).contains("\"template\":" + t.id())
                    .contains("\"jobs\":[\"team/app\",\"team/lib\",\"team/app\"]").doesNotContain("clonedFrom");
        });
        assertThat(jenkinsReads).as("saving reads nothing from Jenkins").isEmpty();
    }

    @Test
    void theNameIsRequiredAndAtMost120Characters() {
        assertThat(templates.create(draft("n".repeat(120), "", APP)).name()).hasSize(120);
        assertThatThrownBy(() -> templates.create(draft("n".repeat(121), "", APP)))
                .satisfies(code(ErrorCode.INVALID_ARGUMENT, "name"));
        assertThatThrownBy(() -> templates.create(draft("   ", "", APP)))
                .satisfies(code(ErrorCode.INVALID_ARGUMENT, "name"));
        assertThatThrownBy(() -> templates.create(draft("\u0000​\n", "", APP)))
                .as("only control and format characters").satisfies(code(ErrorCode.INVALID_ARGUMENT, "name"));
        assertThat(store.templateCount()).isEqualTo(1);
    }

    @Test
    void theDescriptionIsOptionalAndAtMost1000Characters() {
        assertThat(templates.create(draft("a", "", APP)).description()).isNull();
        assertThat(templates.create(draft("b", "d".repeat(1000), APP)).description()).hasSize(1000);
        assertThatThrownBy(() -> templates.create(draft("c", "d".repeat(1001), APP)))
                .satisfies(code(ErrorCode.INVALID_ARGUMENT, "description"));
        assertThat(store.templateCount()).isEqualTo(2);
    }

    @Test
    void theJobListFollowsTheBatchRunLimit() {
        snapshot.set(snapshot(Allowlist.empty(), Set.of(), 3));
        assertThatThrownBy(() -> templates.create(draft("none", "")))
                .satisfies(code(ErrorCode.INVALID_ARGUMENT, "job"));
        assertThat(templates.create(draft("three", "", APP, APP, APP)).jobs()).hasSize(3);
        assertThatThrownBy(() -> templates.create(draft("four", "", APP, APP, APP, LIB)))
                .satisfies(code(ErrorCode.LIMIT_EXCEEDED, "job"))
                .hasMessage("A batch can have at most 3 runs (Settings).");
        assertThat(store.templateCount()).isEqualTo(1);
    }

    @Test
    void atMost500TemplatesAreKept() {
        for (int i = 0; i < TemplateService.MAX_TEMPLATES; i++) {
            store.insertTemplate(new NewTemplate("t" + i, null, List.of(APP), null, null, T0));
        }
        journal.clear();
        assertThatThrownBy(() -> templates.create(draft("one more", "", APP)))
                .satisfies(code(ErrorCode.LIMIT_EXCEEDED, "name"))
                .hasMessageContaining("at most 500 templates");
        assertThat(store.templateCount()).isEqualTo(TemplateService.MAX_TEMPLATES);
        assertThat(journal).isEmpty();

        assertThat(templates.delete(store.templates("t499").getFirst().id())).isPresent();
        assertThat(templates.create(draft("one more", "", APP)).name()).isEqualTo("one more");
        assertThat(store.templateCount()).isEqualTo(TemplateService.MAX_TEMPLATES);
    }

    @Test
    void theStoreCountsTemplatesInTheSameTransaction() {
        assertThat(store.insertTemplate(new NewTemplate("a", null, List.of(APP), null, null, T0), 1)).isPresent();
        assertThat(store.insertTemplate(new NewTemplate("b", null, List.of(APP), null, null, T0), 1)).isEmpty();
        assertThat(store.templateCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------- clone, delete

    @Test
    void aCloneIsANewTemplateAndNeverChangesItsSource() {
        TemplateRecord source = templates.create(draft("Release", "The set", APP, LIB));
        TemplateService.Draft editor = templates.cloneOf(source.id());
        assertThat(editor.name()).isEqualTo("Copy of Release");
        assertThat(editor.description()).isEqualTo("The set");
        assertThat(editor.jobs()).containsExactly(APP, LIB);
        assertThat(editor.clonedFrom()).isEqualTo(source.id());

        TemplateRecord clone = templates.create(editor.withJobs(List.of(LIB, APP, APP)));
        assertThat(clone.id()).isNotEqualTo(source.id());
        assertThat(clone.clonedFrom()).isEqualTo(source.id());
        assertThat(clone.clonedFromName()).isEqualTo("Release");
        assertThat(clone.jobs()).containsExactly(LIB, APP, APP);
        assertThat(store.template(source.id())).as("the source is unchanged").contains(source);
        assertThat(journal.getLast().sensitive().document()).contains("\"clonedFrom\":" + source.id())
                .contains("\"clonedFromName\":\"Release\"");
    }

    @Test
    void aCloneOfALongNameIsCutAndACloneOfADeletedSourceLosesTheLink() {
        TemplateRecord source = templates.create(draft("x".repeat(120), "", APP));
        TemplateService.Draft editor = templates.cloneOf(source.id());
        assertThat(editor.name()).hasSize(120).startsWith("Copy of x");
        assertThat(templates.delete(source.id())).isPresent();
        TemplateRecord clone = templates.create(editor);
        assertThat(clone.clonedFrom()).isNull();
        assertThat(clone.clonedFromName()).isNull();
        assertThatThrownBy(() -> templates.cloneOf(source.id())).satisfies(code(ErrorCode.NOT_FOUND, "template"));
        assertThatThrownBy(() -> templates.cloneOf(-1)).satisfies(code(ErrorCode.NOT_FOUND, "template"));
    }

    @Test
    void deletingATemplateKeepsItsNameOnBatchesAndIsJournaledOnce() {
        TemplateRecord t = templates.create(draft("Nightly", "", APP));
        long batch = store.insertBatch(new NewBatch("Nightly_x", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0,
                null, null, t.id(), t.name(), "password"), List.of(run("team/app", "dev")));
        journal.clear();

        assertThat(templates.delete(t.id())).contains(t);
        assertThat(templates.delete(t.id())).isEmpty();
        assertThat(templates.find(t.id())).isEmpty();
        assertThat(store.batch(batch).orElseThrow().templateName()).isEqualTo("Nightly");
        assertThat(store.batch(batch).orElseThrow().templateId()).isEqualTo(t.id());
        assertThat(journal).singleElement().satisfies(e -> {
            assertThat(e.operation()).isEqualTo(BatchJournal.TEMPLATE_DELETE);
            assertThat(e.job()).isEqualTo("Nightly");
        });
    }

    @Test
    void aBatchCanBeTurnedIntoATemplateEditor() {
        long n = store.insertBatch(launched("Morning"), List.of(run("team/app", "dev"), run("team/lib", "prod"),
                run("team/app", "prod")));
        TemplateService.Draft d = templates.fromBatch(n);
        assertThat(d.name()).isEqualTo("Morning");
        assertThat(d.jobs()).containsExactly(APP, LIB, APP);
        assertThatThrownBy(() -> templates.fromBatch(n + 100)).satisfies(code(ErrorCode.NOT_FOUND, "batch"));
        assertThat(TemplateService.fromJobs(List.of(LIB)).jobs()).containsExactly(LIB);
    }

    // ------------------------------------------------------------------------------- agent view

    @Test
    void theAgentsViewUsesTheAllowlist() {
        TemplateRecord t = templates.create(draft("mixed", "", APP, LIB, APP));
        Allowlist readApp = Allowlist.of(List.of(AllowRule.of("team/app", true, false, false)));
        assertThat(TemplateService.visibility(readApp, t)).isEqualTo(new AgentAccess.Hidden(
                List.of(new AgentAccess.HiddenJob(LIB, "no read"))));
        assertThat(TemplateService.visibleToAgent(readApp, t)).isFalse();
        assertThat(templates.visibleTo(readApp)).isEmpty();

        Allowlist readAll = Allowlist.of(List.of(AllowRule.of("team/**", true, false, false),
                AllowRule.of("team/lib", true, true, false)));
        assertThat(TemplateService.visibleToAgent(readAll, t)).isTrue();
        assertThat(templates.visibleTo(readAll)).containsExactly(t);
        assertThat(TemplateService.launchability(snapshot(readAll, Set.of(), 15), t))
                .isEqualTo(new AgentAccess.CannotLaunch(List.of(APP), true));

        Allowlist all = Allowlist.of(List.of(AllowRule.of("team/**", true, true, false)));
        assertThat(TemplateService.launchability(snapshot(all, Set.of(), 15), t))
                .as("every right, but the launch operation is not enabled")
                .isEqualTo(new AgentAccess.CannotLaunch(List.of(), true));
    }

    @Test
    void theOverviewShowsTheLastLaunchAndTheAgentsRightsWithoutAskingJenkins() {
        snapshot.set(snapshot(Allowlist.of(List.of(AllowRule.of("team/**", true, true, false))), Set.of(), 2));
        TemplateRecord t = templates.create(draft("Pair", "", APP, LIB));
        TemplateRecord big = store.template(store.insertTemplate(new NewTemplate("Big", null, List.of(APP, APP, APP),
                null, null, T0))).orElseThrow();
        long first = store.insertBatch(new NewBatch("1", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null,
                null, t.id(), t.name(), "password"), List.of(run("team/app", "dev"), run("team/lib", "dev")));
        long second = store.insertBatch(new NewBatch("2", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null,
                null, t.id(), t.name(), "password"), List.of(run("team/app", "dev"), run("team/lib", "dev")));
        store.insertBatch(new NewBatch("draft", "agent:bot", "tok", BatchStatus.DRAFT, T0, null, null, null, t.id(),
                t.name(), null), List.of(BatchTestSupport.draftRun("team/app"), BatchTestSupport.draftRun("team/lib")));

        List<TemplateService.Overview> rows = templates.overview(null);
        assertThat(rows).extracting(o -> o.template().name()).containsExactly("Big", "Pair");
        TemplateService.Overview pair = rows.get(1);
        assertThat(pair.lastLaunch()).map(BatchRecord::number).as("drafts are not launches").contains(second);
        assertThat(first).isLessThan(second);
        assertThat(pair.hiddenJobs()).isEmpty();
        assertThat(pair.noTrigger()).isEmpty();
        assertThat(pair.operationDisabled()).isTrue();
        assertThat(pair.agentCanLaunch()).isFalse();
        assertThat(pair.tooManyJobs()).isNull();
        assertThat(rows.getFirst().tooManyJobs()).contains("3 jobs").contains("at most 2 runs");
        assertThat(rows.getFirst().lastLaunch()).isEmpty();
        assertThat(templates.overview("pai")).extracting(o -> o.template().id()).containsExactly(t.id());
        assertThat(big.jobs()).hasSize(3);
        assertThat(jenkinsReads).isEmpty();
    }

    // ------------------------------------------------------------------------------- Jenkins checks

    @Test
    void warningsNameEveryJobWhoseRunWouldBeSkipped() {
        JobName gone = JobName.parse("team/gone");
        JobName off = JobName.parse("team/off");
        JobName folder = JobName.parse("team");
        JobName secret = JobName.parse("team/secret");
        jenkins.put(APP, Optional.of(def(APP, JobKind.PIPELINE, true)));
        jenkins.put(off, Optional.of(def(off, JobKind.FREESTYLE, false)));
        jenkins.put(folder, Optional.of(def(folder, JobKind.FOLDER, false)));
        jenkins.put(secret, Optional.of(def(secret, JobKind.FREESTYLE, true,
                new ParamDefinition("PW", ParamKind.PASSWORD, null, null, null))));
        TemplateRecord t = templates.create(draft("checks", "", APP, gone, off, folder, secret, APP));

        List<TemplateService.JobWarning> w = templates.check(t);
        assertThat(w).extracting(TemplateService.JobWarning::position).containsExactly(2, 3, 4, 5);
        assertThat(w.get(0).text()).isEqualTo(LaunchForms.NOT_FOUND_TEXT);
        assertThat(w.get(1).text()).isEqualTo(RunAbility.DISABLED_TEXT);
        assertThat(w.get(2).text()).isEqualTo(LaunchForms.CONTAINER_TEXT);
        assertThat(w.get(3).text()).contains("PW (password)").endsWith("— will be skipped");
        assertThat(jenkinsReads).singleElement().isEqualTo(t.jobs());
    }

    @Test
    void onlyJobsThatCouldRunCanBeAdded() {
        JobName folder = JobName.parse("team");
        jenkins.put(APP, Optional.of(def(APP, JobKind.PIPELINE, false)));
        jenkins.put(folder, Optional.of(def(folder, JobKind.FOLDER, false)));
        templates.requireAddable(APP); // disabled: allowed, its run will be skipped
        assertThatThrownBy(() -> templates.requireAddable(LIB)).satisfies(code(ErrorCode.NOT_FOUND, "job"));
        assertThatThrownBy(() -> templates.requireAddable(folder)).satisfies(code(ErrorCode.UNSUPPORTED_OBJECT, "job"));
    }

    // ------------------------------------------------------------------------------- fill from last launch

    @Test
    void theLastLaunchFillsTheValuesOnlyWhenItMatchesTheTemplate() throws Exception {
        TemplateRecord t = templates.create(draft("fill", "", APP, LIB));
        assertThatThrownBy(() -> templates.lastLaunchValues(t)).satisfies(code(ErrorCode.INVALID_ARGUMENT, "fill"))
                .hasMessageContaining("not been launched");

        long n = store.insertBatch(new NewBatch("f", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null, null,
                t.id(), t.name(), "password"), List.of(run("team/app", "prod"), run("team/lib", "dev")));
        RerunService.RerunSelection s = templates.lastLaunchValues(t);
        assertThat(s.source().number()).isEqualTo(n);
        assertThat(s.jobs()).containsExactly(APP, LIB);
        assertThat(s.runs().getFirst().values().values()).containsEntry("TARGET", "prod");

        long other = store.insertBatch(new NewBatch("g", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null,
                null, t.id(), t.name(), "password"), List.of(run("team/lib", "dev")));
        assertThatThrownBy(() -> templates.lastLaunchValues(t)).satisfies(code(ErrorCode.INVALID_ARGUMENT, "fill"))
                .hasMessageContaining("#" + other);

        long damaged = store.insertBatch(new NewBatch("h", BatchStore.UI_SOURCE, null, BatchStatus.RUNNING, T0, T0, null,
                null, t.id(), t.name(), "password"), List.of(run("team/app", "dev"), run("team/lib", "dev")));
        BatchTestSupport.sql(dir, "UPDATE batch_run SET job = 'team/lib' WHERE batch = " + damaged + " AND position = 1");
        assertThatThrownBy(() -> templates.lastLaunchValues(t)).satisfies(code(ErrorCode.INVALID_ARGUMENT, "fill"))
                .hasMessageContaining("integrity");
    }

    @Test
    void theDescriptionCleaningKeepsLineBreaksAndTabsOnly() {
        assertThat(TemplateService.cleanDescription(null)).isEmpty();
        assertThat(TemplateService.cleanDescription(" a\r\nb\rc\td\u0000e‮ ")).isEqualTo("a\nb\nc\tde");
    }

    // ------------------------------------------------------------------------------- damaged templates (H10)

    /**
     * The downgrade attack on {@code batches.db}: templates edited in a file whose tags were dropped and whose version
     * records were set back to those of a pre-release build. Such a file is never opened (decision E21): the store is
     * unavailable, the file is left as it is, and Jenkins is never asked.
     */
    @Test
    void aFileDowngradedToAnOlderVersionIsRefusedAndNeverReachesJenkins() throws Exception {
        TemplateRecord release = templates.create(draft("Release", null, APP, LIB));
        TemplateRecord nightly = templates.create(draft("Nightly", null, LIB));
        store.insertBatch(launched("from template"), List.of(run("team/app", "main")));
        store.close();
        jenkinsReads.clear();
        BatchTestSupport.sql(dir, "UPDATE template SET name = 'Release (forged)' WHERE id = " + release.id(),
                "UPDATE template_item SET job = 'team/forged' WHERE template = " + nightly.id(),
                "DROP TABLE template_seal",
                "UPDATE schema_version SET version = 1",
                "PRAGMA user_version = 1");
        byte[] before = java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME));

        store = new BatchStore(dir, new BatchTestSupport.Keys()); // the restart
        templates = service(store);
        assertThat(store.status()).isEqualTo(BatchStoreStatus.OLDER_SCHEMA);
        for (TemplateRecord t : List.of(release, nightly)) {
            assertThatThrownBy(() -> templates.require(t.id())).isInstanceOf(BatchStoreUnavailableException.class);
        }
        assertThatThrownBy(() -> templates.list(null)).isInstanceOf(BatchStoreUnavailableException.class);
        assertThat(jenkinsReads).as("nothing was read from Jenkins").isEmpty();
        assertThat(java.nio.file.Files.readAllBytes(dir.resolve(BatchDatabase.FILE_NAME))).isEqualTo(before);
    }

    @Test
    void aDamagedTemplateIsRefusedForEveryUseButCanBeDeleted() throws Exception {
        TemplateRecord t = templates.create(draft("Release", null, APP, LIB));
        TemplateRecord other = templates.create(draft("Other", null, LIB));
        BatchTestSupport.sql(dir, "UPDATE template_item SET job = 'team/forged' WHERE template = " + t.id());
        long reads = jenkinsReads.size();

        assertThatThrownBy(() -> templates.require(t.id())).satisfies(code(ErrorCode.INVALID_ARGUMENT, "template"))
                .hasMessage("Stored data of template " + t.id() + TemplateService.DAMAGED_SUFFIX);
        assertThatThrownBy(() -> templates.require(999)).satisfies(code(ErrorCode.NOT_FOUND, "template"));
        assertThat(templates.find(t.id())).isEmpty();
        assertThatThrownBy(() -> templates.cloneOf(t.id())).satisfies(code(ErrorCode.INVALID_ARGUMENT, "template"));
        int count = store.templateCount();
        assertThatThrownBy(() -> templates.create(new TemplateService.Draft("Copy", "", List.of(APP), t.id(), null)))
                .as("a clone of a damaged template is never saved").satisfies(code(ErrorCode.INVALID_ARGUMENT, "name"));
        assertThat(store.templateCount()).isEqualTo(count);
        snapshot.set(snapshot(Allowlist.of(List.of(AllowRule.of("team/**", true, true, false))),
                Set.of(AgentAccess.BATCH_CREATE_OPERATION), 15));
        assertThat(templates.visibleTo(Allowlist.of(List.of(AllowRule.of("team/**", true, true, false)))))
                .extracting(TemplateRecord::id).containsExactly(other.id());
        assertThat(templates.overview(null)).extracting(o -> o.template().id()).containsExactly(other.id());
        assertThat(templates.damaged(null)).extracting(BatchStore.DamagedTemplate::id).containsExactly(t.id());
        assertThat(jenkinsReads).as("nothing was read from Jenkins").hasSize((int) reads);

        assertThat(templates.delete(t.id())).as("delete() handles intact templates only").isEmpty();
        assertThat(templates.deleteDamaged(other.id())).as("an intact template is not deleted as damaged").isEmpty();
        assertThat(templates.deleteDamaged(t.id())).map(BatchStore.DamagedTemplate::name).contains("Release");
        assertThat(store.damagedTemplate(t.id())).isEmpty();
        assertThat(templates.find(other.id())).isPresent();
        JournalEntry e = journal.getLast();
        assertThat(e.operation()).isEqualTo(BatchJournal.TEMPLATE_DELETE);
        assertThat(e.sensitive().document()).contains("\"template\":" + t.id()).contains("\"damaged\":true")
                .doesNotContain("forged").doesNotContain("team/");
    }
}
