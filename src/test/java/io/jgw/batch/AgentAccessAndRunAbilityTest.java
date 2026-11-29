package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.CancellationToken;
import io.jgw.core.JobItem;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Agent badges and visibility (decision H2), launch ability of listed jobs, cancellation on lock. */
class AgentAccessAndRunAbilityTest {

    static final Allowlist RULES = Allowlist.of(List.of(AllowRule.of("team/**", true, true, true),
            AllowRule.of("team/ro/**", true, false, false), AllowRule.exclude("team/secret"),
            AllowRule.of("other/deploy", true, true, false)));

    static JobName n(String s) {
        return JobName.parse(s);
    }

    static ParamDefinition p(String name, ParamKind kind) {
        return new ParamDefinition(name, kind, null, null, null);
    }

    static JobItem job(boolean disabled, ParamDefinition... params) {
        return new JobItem(n("team/app"), null, JobKind.PIPELINE, disabled, null, List.of(params));
    }

    // ------------------------------------------------------------------------------- badges

    @Test
    void badgesShowTheRightsOfTheDecidingRule() {
        assertThat(AgentAccess.badge(RULES, n("team/app"))).isEqualTo(new AgentAccess.Badge("RTS", "team/**"));
        assertThat(AgentAccess.badge(RULES, n("team/ro/x"))).isEqualTo(new AgentAccess.Badge("R", "team/ro/**"));
        assertThat(AgentAccess.badge(RULES, n("other/deploy"))).isEqualTo(new AgentAccess.Badge("RT", "other/deploy"));
        AgentAccess.Badge excluded = AgentAccess.badge(RULES, n("team/secret"));
        assertThat(excluded.text()).isEqualTo(AgentAccess.NO_ACCESS);
        assertThat(excluded.tooltip()).isEqualTo("team/secret");
        assertThat(excluded.readable()).isFalse();
        AgentAccess.Badge none = AgentAccess.badge(RULES, n("elsewhere"));
        assertThat(none.text()).isEqualTo(AgentAccess.NO_ACCESS);
        assertThat(none.tooltip()).isEqualTo(AgentAccess.NO_RULE);
        assertThat(AgentAccess.badge(Allowlist.empty(), n("team/app")).readable()).isFalse();
    }

    @Test
    void agentVisibilityIncludesNavigationFoldersOnly() {
        assertThat(AgentAccess.visibleToAgent(RULES, n("team"))).isTrue();
        assertThat(AgentAccess.visibleToAgent(RULES, n("other"))).as("navigation folder").isTrue();
        assertThat(AgentAccess.visibleToAgent(RULES, n("other/build"))).isFalse();
        assertThat(AgentAccess.visibleToAgent(RULES, n("team/secret"))).isFalse();
        assertThat(AgentAccess.visibleToAgent(RULES, n("elsewhere"))).isFalse();
    }

    @Test
    void batchVisibilityAndTemplateLaunchability() {
        assertThat(AgentAccess.batchVisibility(RULES, List.of(n("team/app"), n("team/ro/x"))))
                .isInstanceOf(AgentAccess.Visible.class);
        AgentAccess.BatchVisibility hidden = AgentAccess.batchVisibility(RULES,
                List.of(n("team/app"), n("team/secret"), n("team/secret"), n("elsewhere")));
        assertThat(hidden).isEqualTo(new AgentAccess.Hidden(List.of(new AgentAccess.HiddenJob(n("team/secret"), "no read"),
                new AgentAccess.HiddenJob(n("elsewhere"), "no read"))));

        Set<String> on = Set.of(AgentAccess.BATCH_CREATE_OPERATION);
        assertThat(AgentAccess.templateLaunchability(RULES, List.of(n("team/app"), n("other/deploy")), on))
                .isInstanceOf(AgentAccess.CanLaunch.class);
        assertThat(AgentAccess.templateLaunchability(RULES, List.of(n("team/app"), n("team/ro/x")), on))
                .isEqualTo(new AgentAccess.CannotLaunch(List.of(n("team/ro/x")), false));
        assertThat(AgentAccess.templateLaunchability(RULES, List.of(n("team/app")), Set.of()))
                .isEqualTo(new AgentAccess.CannotLaunch(List.of(), true));
    }

    // ------------------------------------------------------------------------------- run ability

    @Test
    void containersAreNeverLaunchable() {
        for (JobKind k : List.of(JobKind.FOLDER, JobKind.MULTIBRANCH)) {
            RunAbility a = RunAbility.of(new JobItem(n("team"), null, k, false, null, List.of()));
            assertThat(a.kind()).isEqualTo(RunAbility.Kind.NOT_A_JOB);
            assertThat(a.launchable()).isFalse();
        }
    }

    @Test
    void supportedParametersAreRunnableAndDisabledJobsWarn() {
        RunAbility ok = RunAbility.of(job(false, p("A", ParamKind.STRING), p("B", ParamKind.TEXT),
                p("C", ParamKind.BOOLEAN), p("D", ParamKind.CHOICE)));
        assertThat(ok.kind()).isEqualTo(RunAbility.Kind.RUNNABLE);
        assertThat(ok.launchable()).isTrue();
        RunAbility off = RunAbility.of(job(true));
        assertThat(off.kind()).isEqualTo(RunAbility.Kind.DISABLED_WARN);
        assertThat(off.reason()).isEqualTo("Disabled in Jenkins — will be skipped");
        assertThat(off.launchable()).isTrue();
    }

    @Test
    void unsupportedParametersBlockWithTheExactExplanation() {
        RunAbility a = RunAbility.of(job(true, p("BRANCH", ParamKind.STRING), p("DEPLOY_CREDENTIALS", ParamKind.CREDENTIALS),
                p("UPLOAD", ParamKind.FILE)));
        assertThat(a.kind()).as("blocked wins over disabled").isEqualTo(RunAbility.Kind.BLOCKED);
        assertThat(a.launchable()).isFalse();
        assertThat(a.reason()).isEqualTo("Can't run from the gateway: DEPLOY_CREDENTIALS (credentials) and UPLOAD (file) "
                + "are not supported. The gateway never handles Jenkins credentials and cannot upload files, and Jenkins "
                + "would silently use defaults for them.");
        RunAbility one = RunAbility.of(job(false, p("SECRET", ParamKind.PASSWORD)));
        assertThat(one.reason()).isEqualTo("Can't run from the gateway: SECRET (password) is not supported. The gateway "
                + "never handles Jenkins passwords, and Jenkins would silently use defaults for it.");
        RunAbility reserved = RunAbility.of(job(false, p("delay", ParamKind.STRING)));
        assertThat(reserved.kind()).isEqualTo(RunAbility.Kind.BLOCKED);
        assertThat(reserved.reason()).contains("delay (reserved name)").contains("control the build request");
        RunAbility three = RunAbility.of(job(false, p("A", ParamKind.OTHER), p("B", ParamKind.PASSWORD),
                p("C", ParamKind.CREDENTIALS)));
        assertThat(three.reason()).contains("A (other), B (password) and C (credentials) are not supported")
                .contains("credentials or passwords").contains("other types");
    }

    // ------------------------------------------------------------------------------- cancellation on lock

    @Test
    void aVaultLockCancelsEveryRegisteredToken() {
        BatchCancellations c = new BatchCancellations();
        CancellationToken a = c.register();
        CancellationToken b = c.register();
        assertThat(c.registered()).isEqualTo(2);
        c.onLock();
        assertThat(a.isCancelled()).isTrue();
        assertThat(b.isCancelled()).isTrue();
        assertThat(c.registered()).isZero();
        assertThat(c.register().isCancelled()).as("tokens after the lock are fresh").isFalse();
    }
}
