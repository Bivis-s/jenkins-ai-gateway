package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link ParameterMerge} (decision H6) and {@link BatchNames}. */
class ParameterMergeTest {

    private static final JobName PAY = JobName.parse("payments/main");
    private static final JobName BILL = JobName.parse("billing/api");

    private static ParamDefinition string(String name, String def) {
        return new ParamDefinition(name, ParamKind.STRING, def, List.of(), null);
    }

    private static ParamDefinition choice(String name, String... choices) {
        return new ParamDefinition(name, ParamKind.CHOICE, null, List.of(choices), null);
    }

    private static final List<ParamDefinition> PAY_DEFS = List.of(string("BRANCH", "main"), choice("ENV", "dev", "prod"),
            new ParamDefinition("DRY", ParamKind.BOOLEAN, "true", List.of(), null));
    private static final List<ParamDefinition> BILL_DEFS = List.of(string("BRANCH", "main"), choice("ENV", "prod", "dev"),
            string("ONLY_BILL", null));

    private static ParameterMerge.MergedForm form() {
        return ParameterMerge.merge(List.of(new ParameterMerge.RunInput(1, PAY, PAY_DEFS),
                new ParameterMerge.RunInput(2, BILL, BILL_DEFS), new ParameterMerge.RunInput(3, PAY, PAY_DEFS)));
    }

    @Test
    void sameDefinitionInSeveralRunsIsSharedDifferentOnesStaySeparate() {
        ParameterMerge.MergedForm f = form();
        assertThat(f.shared()).extracting(ParameterMerge.Field::id).containsExactly("s:BRANCH", "s:DRY");
        assertThat(f.shared().getFirst().usedBy()).isEqualTo("used by payments/main ×2, billing/api");
        assertThat(f.shared().getFirst().runs()).extracting(ParameterMerge.RunRef::position).containsExactly(1, 2, 3);
        ParameterMerge.Field dry = f.shared().get(1);
        assertThat(dry.usedBy()).as("two runs of one job share a parameter").isEqualTo("used by payments/main ×2");
        assertThat(dry.runs()).extracting(ParameterMerge.RunRef::position).containsExactly(1, 3);
        assertThat(dry.overridable()).isTrue();

        ParameterMerge.JobSection pay = f.sections().get(0);
        assertThat(pay.job()).isEqualTo(PAY);
        assertThat(pay.times()).isEqualTo("×2");
        assertThat(pay.fields()).extracting(ParameterMerge.Field::id).containsExactly("j:payments/main:ENV");
        assertThat(pay.fields().getFirst().differs()).as("choices in another order are another definition").isTrue();
        assertThat(pay.fields().getFirst().overridable()).isTrue();

        ParameterMerge.JobSection bill = f.sections().get(1);
        assertThat(bill.fields()).extracting(ParameterMerge.Field::id).containsExactly("j:billing/api:ENV", "j:billing/api:ONLY_BILL");
        assertThat(bill.fields().get(1).overridable()).isFalse();
    }

    @Test
    void theSameJobTwiceSharesEveryParameterAndOneRunKeepsItsOwnSection() {
        ParameterMerge.MergedForm twice = ParameterMerge.merge(List.of(new ParameterMerge.RunInput(1, PAY, PAY_DEFS),
                new ParameterMerge.RunInput(2, PAY, PAY_DEFS)));
        assertThat(twice.shared()).extracting(ParameterMerge.Field::id).containsExactly("s:BRANCH", "s:ENV", "s:DRY");
        assertThat(twice.shared()).allSatisfy(fl -> {
            assertThat(fl.usedBy()).isEqualTo("used by payments/main ×2");
            assertThat(fl.overridable()).isTrue();
        });
        assertThat(twice.sections()).singleElement().satisfies(s -> assertThat(s.fields()).isEmpty());

        ParameterMerge.MergedForm one = ParameterMerge.merge(List.of(new ParameterMerge.RunInput(1, BILL, BILL_DEFS)));
        assertThat(one.shared()).isEmpty();
        assertThat(one.sections().getFirst().fields()).extracting(ParameterMerge.Field::id)
                .containsExactly("j:billing/api:BRANCH", "j:billing/api:ENV", "j:billing/api:ONLY_BILL");
        assertThat(one.sections().getFirst().fields()).noneMatch(ParameterMerge.Field::overridable);
    }

    @Test
    void initialValuesAreTheJenkinsDefaults() {
        ParameterMerge.FormValues v = ParameterMerge.initialValues(form());
        assertThat(v.fields()).containsEntry("s:BRANCH", "main").containsEntry("j:payments/main:ENV", "dev")
                .containsEntry("j:billing/api:ENV", "prod").containsEntry("s:DRY", "true")
                .containsEntry("j:billing/api:ONLY_BILL", "");
    }

    @Test
    void resolveAppliesOverridesPerRunAndEmptyMeansShared() {
        ParameterMerge.MergedForm f = form();
        Map<String, String> fields = new java.util.HashMap<>(ParameterMerge.initialValues(f).fields());
        fields.put("s:BRANCH", "release");
        Map<Integer, Map<String, String>> r = ParameterMerge.resolve(f, new ParameterMerge.FormValues(fields,
                Map.of("s:BRANCH", Map.of(2, "hotfix", 3, ""), "s:DRY", Map.of(3, "false"))));
        assertThat(r.get(1)).containsEntry("BRANCH", "release").containsEntry("DRY", "true").containsEntry("ENV", "dev");
        assertThat(r.get(2)).containsEntry("BRANCH", "hotfix").containsEntry("ENV", "prod").doesNotContainKey("DRY");
        assertThat(r.get(3)).containsEntry("BRANCH", "release").containsEntry("DRY", "false");
    }

    @Test
    void anIncompleteOrForeignFormIsRefused() {
        ParameterMerge.MergedForm f = form();
        Map<String, String> fields = new java.util.HashMap<>(ParameterMerge.initialValues(f).fields());
        fields.remove("j:billing/api:ENV");
        assertThatThrownBy(() -> ParameterMerge.resolve(f, new ParameterMerge.FormValues(fields, Map.of())))
                .isInstanceOf(ParameterMerge.IncompleteFormException.class);
        Map<String, String> all = ParameterMerge.initialValues(f).fields();
        assertThatThrownBy(() -> ParameterMerge.resolve(f, new ParameterMerge.FormValues(all,
                Map.of("j:billing/api:ONLY_BILL", Map.of(2, "x"))))).as("no overrides for a field of one run")
                .isInstanceOf(ParameterMerge.IncompleteFormException.class);
        assertThatThrownBy(() -> ParameterMerge.resolve(f, new ParameterMerge.FormValues(all,
                Map.of("s:BRANCH", Map.of(9, "x"))))).isInstanceOf(ParameterMerge.IncompleteFormException.class);
    }

    @Test
    void identicalRunsAreWarned() {
        ParameterMerge.MergedForm f = form();
        Map<Integer, Map<String, String>> r = ParameterMerge.resolve(f, ParameterMerge.initialValues(f));
        List<ParameterMerge.RunRef> runs = List.of(new ParameterMerge.RunRef(1, PAY), new ParameterMerge.RunRef(2, BILL),
                new ParameterMerge.RunRef(3, PAY));
        assertThat(ParameterMerge.identicalRunWarnings(runs, r))
                .containsExactly("2 identical runs of payments/main — Jenkins may merge them into one build");
        Map<Integer, Map<String, String>> changed = new java.util.HashMap<>(r);
        changed.put(3, Map.of("BRANCH", "other"));
        assertThat(ParameterMerge.identicalRunWarnings(runs, changed)).isEmpty();
    }

    @Test
    void theFingerprintChangesWithTheStructure() {
        String a = ParameterMerge.fingerprint(List.of(new ParameterMerge.FingerprintRun(1, PAY, null, PAY_DEFS)));
        assertThat(ParameterMerge.fingerprint(List.of(new ParameterMerge.FingerprintRun(1, PAY, null, PAY_DEFS)))).isEqualTo(a);
        assertThat(ParameterMerge.fingerprint(List.of(new ParameterMerge.FingerprintRun(1, PAY, null,
                List.of(string("BRANCH", "develop")))))).isNotEqualTo(a);
        assertThat(ParameterMerge.fingerprint(List.of(new ParameterMerge.FingerprintRun(1, PAY, "skipped", PAY_DEFS))))
                .isNotEqualTo(a);
    }

    @Test
    void defaultBatchNames() {
        ZonedDateTime t = ZonedDateTime.of(2026, 3, 14, 10, 22, 5, 0, ZoneOffset.UTC);
        assertThat(BatchNames.defaultName(List.of(PAY, BILL, PAY), t)).isEqualTo("payments_main+2_2026-03-14T10:22:05");
        assertThat(BatchNames.defaultName(List.of(BILL), t)).isEqualTo("billing_api_2026-03-14T10:22:05");
        String longName = BatchNames.defaultName(List.of(JobName.parse("a".repeat(200))), t);
        assertThat(longName).hasSizeLessThanOrEqualTo(BatchStore.MAX_NAME_LENGTH).endsWith("_2026-03-14T10:22:05");
        assertThat(BatchNames.clean("  nightly\u0000 run \n")).isEqualTo("nightly run");
    }

    @Test
    void theDefaultNameOfALaunchUsesUtcNotTheProcessTimeZone() {
        // an instant whose UTC date and time differ from those of most other zones: only UTC renders this stamp
        java.time.Instant now = java.time.Instant.parse("2026-03-14T23:59:30Z");
        LaunchPlan.Run run = new LaunchPlan.Run(PAY, io.jgw.core.JobKind.PIPELINE, Map.of(), List.of(), null);
        assertThat(LaunchService.batchName(new LaunchPlan("", List.of(run, run), null, null, null, null), now))
                .isEqualTo("payments_main+1_2026-03-14T23:59:30");
        assertThat(LaunchService.batchName(new LaunchPlan("", List.of(run), null, null, 7L, "Release set"), now))
                .isEqualTo("Release set_2026-03-14T23:59:30");
        assertThat(LaunchService.batchName(new LaunchPlan("typed", List.of(run), null, null, null, null), now))
                .isEqualTo("typed");
    }
}
