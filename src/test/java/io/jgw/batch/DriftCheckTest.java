package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.JobDefinition;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The comparison of a stored run with the job's current definition (decision H11): one test per kind of change, with
 * the proposed value, whether the launch is blocked, the caption shown in the admin UI and the value-free line for the
 * agent.
 */
class DriftCheckTest {

    private static final JobName JOB = JobName.parse("team/app");

    private static ParamDefinition string(String name, String def) {
        return new ParamDefinition(name, ParamKind.STRING, def, null, null);
    }

    private static ParamDefinition choice(String name, String def, String... choices) {
        return new ParamDefinition(name, ParamKind.CHOICE, def, List.of(choices), null);
    }

    private static ParamDefinition bool(String name, String def) {
        return new ParamDefinition(name, ParamKind.BOOLEAN, def, null, null);
    }

    private static DriftCheck.RunDrift compare(List<ParamDefinition> old, Map<String, String> values,
                                               List<ParamDefinition> now) {
        return DriftCheck.compare(3, JOB, new RunValues(values, old),
                Optional.of(new JobDefinition(JOB, JobKind.PIPELINE, true, now)));
    }

    private static DriftCheck.ParamChange only(DriftCheck.RunDrift d) {
        assertThat(d.changes()).hasSize(1);
        return d.changes().getFirst();
    }

    @Test
    void nothingChangedProposesTheStoredValues() {
        List<ParamDefinition> defs = List.of(string("BRANCH", "main"), choice("TARGET", "dev", "dev", "prod"));
        DriftCheck.RunDrift d = compare(defs, Map.of("BRANCH", "release", "TARGET", "prod"), defs);
        assertThat(d.unchanged()).isTrue();
        assertThat(d.blocksLaunch()).isFalse();
        assertThat(d.position()).isEqualTo(3);
        assertThat(d.proposed()).containsExactly(Map.entry("BRANCH", "release"), Map.entry("TARGET", "prod"));
    }

    @Test
    void addedParameterGetsItsDefault() {
        DriftCheck.RunDrift d = compare(List.of(string("BRANCH", "main")), Map.of("BRANCH", "x"),
                List.of(string("BRANCH", "main"), string("REGION", "eu")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.ADDED);
        assertThat(c.proposedValue()).isEqualTo("eu");
        assertThat(c.blocksLaunch()).isFalse();
        assertThat(c.caption()).isEqualTo("New parameter");
        assertThat(c.describe()).isEqualTo("REGION added");
        assertThat(d.proposed()).containsEntry("REGION", "eu").containsEntry("BRANCH", "x");
        assertThat(d.unchanged()).isFalse();
    }

    @Test
    void removedParameterIsNotSent() {
        DriftCheck.RunDrift d = compare(List.of(string("BRANCH", "main"), string("OLD", "")),
                Map.of("BRANCH", "x", "OLD", "legacy"), List.of(string("BRANCH", "main")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.REMOVED);
        assertThat(c.proposedValue()).isNull();
        assertThat(c.caption()).isEqualTo("Removed in Jenkins (was: legacy)");
        assertThat(c.describe()).isEqualTo("OLD removed").doesNotContain("legacy");
        assertThat(d.proposed()).containsOnlyKeys("BRANCH");
        assertThat(d.blocksLaunch()).isFalse();
    }

    @Test
    void changedDefaultKeepsTheStoredValueAndOffersTheNewDefault() {
        DriftCheck.RunDrift d = compare(List.of(string("BRANCH", "main")), Map.of("BRANCH", "main"),
                List.of(string("BRANCH", "develop")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.DEFAULT_CHANGED);
        assertThat(c.proposedValue()).isEqualTo("main");
        assertThat(c.newDefault()).isEqualTo("develop");
        assertThat(c.caption()).isEqualTo("Default is now “develop” (was “main”)");
        assertThat(c.describe()).isEqualTo("BRANCH default changed").doesNotContain("develop");
        assertThat(d.blocksLaunch()).isFalse();
    }

    @Test
    void changedChoicesThatStillContainTheValueKeepIt() {
        DriftCheck.RunDrift d = compare(List.of(choice("TARGET", "dev", "dev", "prod", "old")), Map.of("TARGET", "prod"),
                List.of(choice("TARGET", "dev", "dev", "prod", "stage")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.CHOICES_CHANGED_KEPT);
        assertThat(c.proposedValue()).isEqualTo("prod");
        assertThat(c.choicesAdded()).containsExactly("stage");
        assertThat(c.choicesRemoved()).containsExactly("old");
        assertThat(c.caption()).isEqualTo("Choices changed: +stage, −old");
        assertThat(c.describe()).isEqualTo("TARGET choices changed");
        assertThat(d.blocksLaunch()).isFalse();
    }

    @Test
    void aValueThatIsNoLongerAChoiceBlocksTheLaunch() {
        DriftCheck.RunDrift d = compare(List.of(choice("TARGET", "dev", "dev", "prod")), Map.of("TARGET", "prod"),
                List.of(choice("TARGET", "dev", "dev", "stage")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.CHOICES_CHANGED_LOST);
        assertThat(c.proposedValue()).isNull();
        assertThat(c.blocksLaunch()).isTrue();
        assertThat(c.caption()).isEqualTo("“prod” is no longer a choice — pick a value");
        assertThat(c.describe()).isEqualTo("TARGET choices changed, old value missing").doesNotContain("prod");
        assertThat(d.blocksLaunch()).isTrue();
        assertThat(d.proposed()).doesNotContainKey("TARGET");
        DriftReport report = new DriftReport(41, Instant.parse("2030-01-01T10:00:00Z"), List.of(d));
        assertThat(report.blocksLaunch()).isTrue();
    }

    @Test
    void typeChangeKeepsAValueTheNewTypeAccepts() {
        DriftCheck.RunDrift d = compare(List.of(string("TARGET", "dev")), Map.of("TARGET", "prod"),
                List.of(choice("TARGET", "dev", "dev", "prod")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.TYPE_CHANGED_KEPT);
        assertThat(c.proposedValue()).isEqualTo("prod");
        assertThat(c.caption()).isEqualTo("Type changed: string → choice");
        assertThat(d.blocksLaunch()).isFalse();
    }

    @Test
    void typeChangeReplacesAValueTheNewTypeRefusesWithTheDefault() {
        DriftCheck.RunDrift d = compare(List.of(string("DRY_RUN", "no")), Map.of("DRY_RUN", "yes"),
                List.of(bool("DRY_RUN", "false")));
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.TYPE_CHANGED_REPLACED);
        assertThat(c.proposedValue()).isEqualTo("false");
        assertThat(c.caption()).isEqualTo("Type changed: string → boolean, old value “yes” replaced by default");
        assertThat(c.describe()).doesNotContain("yes");
        assertThat(d.proposed()).containsEntry("DRY_RUN", "false");
    }

    @Test
    void anUnsupportedNewParameterSkipsTheRun() {
        DriftCheck.RunDrift d = compare(List.of(string("BRANCH", "main")), Map.of("BRANCH", "x"),
                List.of(string("BRANCH", "main"), new ParamDefinition("SECRET", ParamKind.PASSWORD, null, null, null)));
        assertThat(d.fate()).isEqualTo(DriftCheck.Fate.SKIP_UNSUPPORTED);
        DriftCheck.ParamChange c = only(d);
        assertThat(c.kind()).isEqualTo(DriftCheck.Kind.UNSUPPORTED_ADDED);
        assertThat(c.caption()).isEqualTo("Can't run: SECRET (password) is not supported");
        assertThat(d.proposed()).isEmpty();
        assertThat(d.unchanged()).isFalse();
        assertThat(d.blocksLaunch()).as("a skipped run blocks nothing").isFalse();
    }

    @Test
    void aMissingJobIsSkipped() {
        DriftCheck.RunDrift d = DriftCheck.compare(1, JOB, new RunValues(Map.of("A", "1"), List.of(string("A", ""))),
                Optional.empty());
        assertThat(d.fate()).isEqualTo(DriftCheck.Fate.SKIP_MISSING);
        assertThat(d.fateText()).isEqualTo(LaunchForms.NOT_FOUND_TEXT);
        assertThat(d.current()).isNull();
        assertThat(d.proposed()).isEmpty();
    }

    @Test
    void aDisabledJobIsSkipped() {
        List<ParamDefinition> defs = List.of(string("A", ""));
        DriftCheck.RunDrift d = DriftCheck.compare(1, JOB, new RunValues(Map.of("A", "1"), defs),
                Optional.of(new JobDefinition(JOB, JobKind.PIPELINE, false, defs)));
        assertThat(d.fate()).isEqualTo(DriftCheck.Fate.SKIP_DISABLED);
        assertThat(d.changes()).isEmpty();
        assertThat(d.unchanged()).isFalse();
    }

    @Test
    void aJobThatBecameAFolderIsSkipped() {
        DriftCheck.RunDrift d = DriftCheck.compare(1, JOB, new RunValues(Map.of(), List.of()),
                Optional.of(new JobDefinition(JOB, JobKind.FOLDER, true, List.of())));
        assertThat(d.fate()).isEqualTo(DriftCheck.Fate.SKIP_UNSUPPORTED);
    }

    @Test
    void aDraftRunKeepsItsValuesWhereTheDefinitionAcceptsThem() {
        DriftCheck.RunDrift d = DriftCheck.compare(1, JOB, new RunValues(Map.of("TARGET", "prod", "BRANCH", "x"), null),
                Optional.of(new JobDefinition(JOB, JobKind.PIPELINE, true,
                        List.of(choice("TARGET", "dev", "dev", "stage"), string("BRANCH", "main")))));
        assertThat(d.proposed()).containsEntry("TARGET", "dev").containsEntry("BRANCH", "x");
        assertThat(d.changes()).extracting(DriftCheck.ParamChange::kind).containsOnly(DriftCheck.Kind.ADDED);
    }

    @Test
    void longValuesAreCutInCaptions() {
        String longValue = "v".repeat(200);
        DriftCheck.RunDrift d = compare(List.of(string("A", "")), Map.of("A", "x"), List.of(string("A", longValue)));
        assertThat(only(d).caption()).contains("v".repeat(80) + "…").doesNotContain("v".repeat(81));
    }

    @Test
    void theReportCountsChangesOncePerJobAndSummarizes() {
        List<ParamDefinition> old = List.of(string("BRANCH", "main"));
        List<ParamDefinition> now = List.of(string("BRANCH", "develop"), string("NEW", ""));
        JobDefinition def = new JobDefinition(JOB, JobKind.PIPELINE, true, now);
        DriftCheck.RunDrift a = DriftCheck.compare(1, JOB, new RunValues(Map.of("BRANCH", "a"), old), Optional.of(def));
        DriftCheck.RunDrift b = DriftCheck.compare(2, JOB, new RunValues(Map.of("BRANCH", "b"), old), Optional.of(def));
        DriftCheck.RunDrift gone = DriftCheck.compare(3, JobName.parse("team/gone"), new RunValues(Map.of(), List.of()),
                Optional.empty());
        DriftReport report = new DriftReport(41, Instant.parse("2030-01-01T10:00:00Z"), List.of(a, b, gone));
        assertThat(report.isEmpty()).isFalse();
        assertThat(report.changeCount()).isEqualTo(3);
        assertThat(report.summary(ZoneOffset.UTC)).isEqualTo("3 changes in Jenkins since batch #41 (2030-01-01 10:00)");
        assertThat(report.changedJobs()).containsExactly(JOB, JobName.parse("team/gone"));
        assertThat(report.run(2)).contains(b);
    }
}
