package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.JobName;
import io.jgw.core.Permission;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Proposals of "Grant access" (decision H11): what is proposed is exactly what will be stored, a new rule never drops
 * the constraints or rights of the rule that decides today, and a folder rule is offered only when it really gives
 * every job the needed rights. A grant of trigger includes stop (decision H25); a read-only grant never adds it.
 */
class AccessGrantsTest {

    private static final Map<String, List<String>> ENV_DEV = Map.of("ENV", List.of("dev"));

    private static AccessGrants.Need need(String job, boolean trigger) {
        return new AccessGrants.Need(JobName.parse(job), trigger);
    }

    private static List<JobName> index(String... names) {
        return java.util.Arrays.stream(names).map(JobName::parse).toList();
    }

    @Test
    void nothingIsProposedWhenTheAgentHasTheRights() {
        Allowlist a = Allowlist.of(List.of(AllowRule.of("team/**", true, true, false)));
        AccessGrants.Proposal p = AccessGrants.propose(a, List.of(need("team/app", true)), null, false);
        assertThat(p.missing()).isEmpty();
        assertThat(p.options()).isEmpty();
    }

    @Test
    void exactRulesCopyTheConstraintsRightsAndNoteOfTheDecidingRule() {
        Allowlist a = Allowlist.of(List.of(new AllowRule("team/**", true, false, true, ENV_DEV, "team note")));
        AccessGrants.Proposal p = AccessGrants.propose(a, List.of(need("team/app", true), need("team/lib", true),
                need("team/app", false)), null, false);
        assertThat(p.missing()).extracting(n -> n.job().fullName()).containsExactly("team/app", "team/lib");
        AccessGrants.Option exact = p.option(AccessGrants.EXACT).orElseThrow();
        assertThat(exact.replace()).isEmpty();
        assertThat(exact.add()).containsExactly(new AllowRule("team/app", true, true, true, ENV_DEV, "team note"),
                new AllowRule("team/lib", true, true, true, ENV_DEV, "team note"));
        Allowlist after = AccessGrants.apply(a, exact.add(), exact.replace());
        assertThat(after.allows(JobName.parse("team/app"), Permission.TRIGGER)).isTrue();
        assertThat(after.effectiveRule(JobName.parse("team/lib")).orElseThrow().parameterConstraints()).isEqualTo(ENV_DEV);
    }

    @Test
    void anExistingExactRuleGetsTheMissingRightAddedInPlace() {
        Allowlist a = Allowlist.of(List.of(new AllowRule("team/app", true, false, false, ENV_DEV, "n")));
        AccessGrants.Option exact = AccessGrants.propose(a, List.of(need("team/app", true)), null, false)
                .option(AccessGrants.EXACT).orElseThrow();
        assertThat(exact.add()).isEmpty();
        assertThat(exact.replace()).as("stop is granted with trigger (H25)")
                .containsExactly(new AllowRule("team/app", true, true, true, ENV_DEV, "n"));
        assertThat(exact.replaces(exact.replace().getFirst())).isTrue();
    }

    @Test
    void aFolderRuleCoversEveryJobAndCountsTheOtherItems() {
        Allowlist a = Allowlist.of(List.of(new AllowRule("team/**", true, false, false, ENV_DEV, "team")));
        AccessGrants.Proposal p = AccessGrants.propose(a, List.of(need("team/web/app", true), need("team/web/api", true)),
                index("team", "team/web", "team/web/app", "team/web/api", "team/web/docs", "team/other"), false);
        AccessGrants.Option prefix = p.option(AccessGrants.PREFIX).orElseThrow();
        assertThat(prefix.add()).containsExactly(new AllowRule("team/web/**", true, true, true, ENV_DEV, "team"));
        assertThat(prefix.otherItems()).isEqualTo(1); // team/web/docs
        assertThat(prefix.atLeast()).isFalse();
        AccessGrants.Proposal truncated = AccessGrants.propose(a, List.of(need("team/web/app", true)),
                index("team/web/app"), true);
        assertThat(truncated.option(AccessGrants.PREFIX).orElseThrow().atLeast()).isTrue();
        assertThat(AccessGrants.propose(a, List.of(need("team/web/app", true)), null, false)
                .option(AccessGrants.PREFIX).orElseThrow().otherItems()).as("unknown without the index").isNull();
    }

    @Test
    void noFolderRuleForTopLevelJobsOrWhenADeeperRuleKeepsDeciding() {
        Allowlist empty = Allowlist.empty();
        assertThat(AccessGrants.propose(empty, List.of(need("app", false)), null, false).option(AccessGrants.PREFIX))
                .isEmpty();
        assertThat(AccessGrants.propose(empty, List.of(need("a/x", false), need("b/y", false)), null, false)
                .option(AccessGrants.PREFIX)).as("no common folder").isEmpty();
        Allowlist deeper = Allowlist.of(List.of(AllowRule.of("team/app", true, false, false)));
        AccessGrants.Proposal p = AccessGrants.propose(deeper, List.of(need("team/app", true), need("team/lib", true)),
                null, false);
        assertThat(p.option(AccessGrants.PREFIX)).as("the exact rule team/app would still decide").isEmpty();
        assertThat(p.option(AccessGrants.EXACT)).isPresent();
    }

    @Test
    void anExistingFolderRuleGetsTheMissingRightAddedInPlace() {
        Allowlist a = Allowlist.of(List.of(new AllowRule("team/**", true, false, false, ENV_DEV, "n")));
        AccessGrants.Option prefix = AccessGrants.propose(a, List.of(need("team/app", true)), null, false)
                .option(AccessGrants.PREFIX).orElseThrow();
        assertThat(prefix.add()).isEmpty();
        assertThat(prefix.replace()).containsExactly(new AllowRule("team/**", true, true, true, ENV_DEV, "n"));
    }

    @Test
    void aTriggerGrantWithoutADecidingRuleAddsReadTriggerAndStop() {
        AccessGrants.Proposal p = AccessGrants.propose(Allowlist.empty(), List.of(need("team/web/app", true),
                need("team/web/api", true)), null, false);
        assertThat(p.missing()).extracting(AccessGrants.Need::rights).containsOnly("read + trigger + stop");
        assertThat(p.option(AccessGrants.EXACT).orElseThrow().add()).containsExactly(
                AllowRule.of("team/web/app", true, true, true), AllowRule.of("team/web/api", true, true, true));
        assertThat(p.option(AccessGrants.PREFIX).orElseThrow().add())
                .containsExactly(AllowRule.of("team/web/**", true, true, true));
    }

    @Test
    void aReadGrantNeverAddsTriggerOrStop() {
        AccessGrants.Proposal p = AccessGrants.propose(Allowlist.empty(), List.of(need("team/web/app", false),
                need("team/web/api", false)), null, false);
        assertThat(p.missing()).extracting(AccessGrants.Need::rights).containsOnly("read");
        assertThat(p.option(AccessGrants.EXACT).orElseThrow().add()).containsExactly(
                AllowRule.of("team/web/app", true, false, false), AllowRule.of("team/web/api", true, false, false));
        assertThat(p.option(AccessGrants.PREFIX).orElseThrow().add())
                .containsExactly(AllowRule.of("team/web/**", true, false, false));
        AccessGrants.Proposal exact = AccessGrants.propose(Allowlist.of(List.of(AllowRule.exclude("team/web/app"))),
                List.of(need("team/web/app", false)), null, false);
        assertThat(exact.option(AccessGrants.EXACT).orElseThrow().replace())
                .containsExactly(AllowRule.of("team/web/app", true, false, false));
        AccessGrants.Proposal prefix = AccessGrants.propose(Allowlist.of(List.of(AllowRule.exclude("team/web/**"))),
                List.of(need("team/web/app", false)), null, false);
        assertThat(prefix.option(AccessGrants.PREFIX).orElseThrow().replace())
                .containsExactly(AllowRule.of("team/web/**", true, false, false));
    }

    @Test
    void aJobThatCanBeTriggeredButNotStoppedIsNotMissing() {
        Allowlist a = Allowlist.of(List.of(AllowRule.of("team/app", true, true, false)));
        AccessGrants.Proposal p = AccessGrants.propose(a, List.of(need("team/app", true)), null, false);
        assertThat(p.missing()).isEmpty();
        assertThat(p.options()).isEmpty();
    }

    @Test
    void aRuleCopiedFromTheDecidingRuleKeepsItsConstraintsAndGetsStop() {
        Allowlist a = Allowlist.of(List.of(new AllowRule("team/**", true, false, false, ENV_DEV, "team note")));
        AccessGrants.Option exact = AccessGrants.propose(a, List.of(need("team/app", true)), null, false)
                .option(AccessGrants.EXACT).orElseThrow();
        assertThat(exact.add()).containsExactly(new AllowRule("team/app", true, true, true, ENV_DEV, "team note"));
        Allowlist trigger = Allowlist.of(List.of(new AllowRule("team/**", true, true, false, ENV_DEV, "team note"),
                AllowRule.exclude("team/app")));
        AccessGrants.Option read = AccessGrants.propose(trigger, List.of(need("team/app", false)), null, false)
                .option(AccessGrants.EXACT).orElseThrow();
        assertThat(read.replace()).as("a read grant widens the exclusion to read only")
                .containsExactly(AllowRule.of("team/app", true, false, false));
    }

    @Test
    void overridingAnExclusionIsSaidAndCopiesNothingFromIt() {
        Allowlist a = Allowlist.of(List.of(AllowRule.of("team/**", true, true, false), AllowRule.exclude("team/secret/**")));
        AccessGrants.Option exact = AccessGrants.propose(a, List.of(need("team/secret/app", false)), null, false)
                .option(AccessGrants.EXACT).orElseThrow();
        assertThat(exact.add()).containsExactly(AllowRule.of("team/secret/app", true, false, false));
        assertThat(exact.warnings()).singleElement().asString().contains("team/secret/**");
    }

    @Test
    void theKeyChangesWithTheRules() {
        Allowlist a = Allowlist.empty();
        String k1 = AccessGrants.propose(a, List.of(need("team/app", false)), null, false)
                .option(AccessGrants.EXACT).orElseThrow().key();
        String k2 = AccessGrants.propose(a, List.of(need("team/app", true)), null, false)
                .option(AccessGrants.EXACT).orElseThrow().key();
        String k3 = AccessGrants.propose(Allowlist.of(List.of(new AllowRule("team/**", true, false, false, ENV_DEV, ""))),
                List.of(need("team/app", true)), null, false).option(AccessGrants.EXACT).orElseThrow().key();
        assertThat(k1).isNotEqualTo(k2).isNotEqualTo(k3).hasSize(32);
        assertThat(k2).isNotEqualTo(k3);
        AllowRule withStop = AllowRule.of("team/app", true, true, true);
        AllowRule withoutStop = AllowRule.of("team/app", true, true, false);
        assertThat(AccessGrants.key(AccessGrants.EXACT, List.of(withStop), List.of()))
                .as("the fingerprint covers the stop flag")
                .isNotEqualTo(AccessGrants.key(AccessGrants.EXACT, List.of(withoutStop), List.of()));
    }

    @Test
    void theRunSummaryNamesSucceededFailedAndOtherRuns() {
        assertThat(BatchSummary.of(Map.of(RunStatus.SUCCESS, 3, RunStatus.FAILURE, 1, RunStatus.SKIPPED, 1)))
                .isEqualTo("3 ✓ · 1 ✗ · 1 skipped");
        assertThat(BatchSummary.of(Map.of(RunStatus.ERROR, 1, RunStatus.FAILURE, 1, RunStatus.QUEUED, 2,
                RunStatus.RUNNING, 1))).isEqualTo("2 ✗ · 3 running");
        assertThat(BatchSummary.of(Map.of())).isEmpty();
        assertThat(BatchSummary.of(null)).isEmpty();
    }
}
