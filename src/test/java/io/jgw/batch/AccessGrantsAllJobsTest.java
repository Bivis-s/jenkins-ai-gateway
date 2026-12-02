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
 * "Grant access" and the rule {@code **} (decision B8): a proposal never creates or changes {@code **}, and a grant
 * under an existing {@code **} works like under any other prefix (the new rule keeps the rights and constraints of the
 * rule that decides today).
 */
class AccessGrantsAllJobsTest {

    private static final Map<String, List<String>> ENV_DEV = Map.of("ENV", List.of("dev"));

    private static AccessGrants.Need need(String job, boolean trigger) {
        return new AccessGrants.Need(JobName.parse(job), trigger);
    }

    private static void assertNoDoubleStar(AccessGrants.Proposal p) {
        for (AccessGrants.Option o : p.options()) {
            assertThat(o.rules()).as(o.id()).noneMatch(AllowRule::isAllJobs);
        }
    }

    @Test
    void topLevelJobsGetNoFolderOptionAndNeverDoubleStar() {
        assertThat(AccessGrants.commonFolder(List.of(need("top", false)))).isEmpty();
        assertThat(AccessGrants.commonFolder(List.of(need("a/x", false), need("top", true)))).isEmpty();
        assertThat(AccessGrants.commonFolder(List.of(need("a/x", false), need("b/y", true)))).isEmpty();
        for (Allowlist a : List.of(Allowlist.empty(), Allowlist.of(List.of(AllowRule.exclude("**"))))) {
            for (List<AccessGrants.Need> needs : List.of(List.of(need("top", false)),
                    List.of(need("top", true), need("other", true)),
                    List.of(need("a/x", true), need("b/y", false)))) {
                AccessGrants.Proposal p = AccessGrants.propose(a, needs, List.of(JobName.parse("top")), false);
                assertThat(p.option(AccessGrants.PREFIX)).isEmpty();
                assertNoDoubleStar(p);
            }
        }
    }

    @Test
    void aGrantUnderDoubleStarCopiesItsConstraintsAndNeverWidensIt() {
        AllowRule all = new AllowRule("**", true, false, false, ENV_DEV, "all");
        Allowlist a = Allowlist.of(List.of(all));
        AccessGrants.Proposal p = AccessGrants.propose(a, List.of(need("team/app", true), need("team/lib", true)),
                null, false);
        assertNoDoubleStar(p);
        AccessGrants.Option exact = p.option(AccessGrants.EXACT).orElseThrow();
        assertThat(exact.replace()).isEmpty();
        assertThat(exact.add()).extracting(AllowRule::pattern).containsExactly("team/app", "team/lib");
        assertThat(exact.add()).allSatisfy(r -> {
            assertThat(r.parameterConstraints()).isEqualTo(ENV_DEV);
            assertThat(r.trigger()).isTrue();
        });
        AccessGrants.Option prefix = p.option(AccessGrants.PREFIX).orElseThrow();
        assertThat(prefix.replace()).isEmpty();
        assertThat(prefix.add()).extracting(AllowRule::pattern).containsExactly("team/**");
        assertThat(prefix.add().getFirst().parameterConstraints()).isEqualTo(ENV_DEV);
        Allowlist after = AccessGrants.apply(a, exact.add(), exact.replace());
        assertThat(after.allows(JobName.parse("team/app"), Permission.TRIGGER)).isTrue();
        assertThat(after.allows(JobName.parse("other"), Permission.TRIGGER)).isFalse();
        assertThat(after.rules()).contains(all);
    }

    @Test
    void topLevelGrantUnderAHiddenDoubleStarIsAnExactRuleWithAWarning() {
        Allowlist a = Allowlist.of(List.of(AllowRule.exclude("**")));
        AccessGrants.Proposal p = AccessGrants.propose(a, List.of(need("top", false)), null, false);
        AccessGrants.Option exact = p.option(AccessGrants.EXACT).orElseThrow();
        assertThat(exact.add()).extracting(AllowRule::pattern).containsExactly("top");
        assertThat(exact.warnings()).isNotEmpty();
        assertNoDoubleStar(p);
    }
}
