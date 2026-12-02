package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AllowlistTest {

    private static JobName j(String s) {
        return JobName.parse(s);
    }

    @Test
    void jobWithoutRuleIsInvisible() {
        Allowlist list = Allowlist.of(List.of(AllowRule.of("a/b", true, false, false)));
        assertThat(list.match(j("a/c"))).isEmpty();
        assertThat(list.allows(j("a/c"), Permission.READ)).isFalse();
        assertThat(list.visibility(j("a/c"))).isEqualTo(Allowlist.Visibility.HIDDEN);
        assertThat(Allowlist.empty().allows(j("a"), Permission.READ)).isFalse();
    }

    @Test
    void exactBeatsPrefixAndRightsAreNotMerged() {
        Allowlist list = Allowlist.of(List.of(
                AllowRule.of("team/**", true, true, true),
                AllowRule.of("team/app", true, false, false)));
        assertThat(list.allows(j("team/app"), Permission.READ)).isTrue();
        assertThat(list.allows(j("team/app"), Permission.TRIGGER)).isFalse();
        assertThat(list.allows(j("team/app"), Permission.STOP)).isFalse();
        assertThat(list.allows(j("team/other"), Permission.TRIGGER)).isTrue();
        assertThat(list.match(j("team/app")).orElseThrow().pattern()).isEqualTo("team/app");
    }

    @Test
    void longerPrefixBeatsShorterRegardlessOfOrder() {
        List<AllowRule> rules = List.of(
                AllowRule.of("a/b/**", true, false, false),
                AllowRule.of("a/**", true, true, false));
        for (List<AllowRule> order : List.of(rules, rules.reversed())) {
            Allowlist list = Allowlist.of(order);
            assertThat(list.allows(j("a/b/c"), Permission.TRIGGER)).isFalse();
            assertThat(list.allows(j("a/b/c/d"), Permission.READ)).isTrue();
            assertThat(list.allows(j("a/x"), Permission.TRIGGER)).isTrue();
            assertThat(list.match(j("a/b/c")).orElseThrow().pattern()).isEqualTo("a/b/**");
        }
    }

    @Test
    void ruleWithoutReadExcludesFromBroaderPrefix() {
        Allowlist list = Allowlist.of(List.of(
                AllowRule.of("a/**", true, true, true),
                AllowRule.exclude("a/secret/**"),
                AllowRule.exclude("a/hidden")));
        assertThat(list.allows(j("a/secret/x"), Permission.READ)).isFalse();
        assertThat(list.allows(j("a/hidden"), Permission.READ)).isFalse();
        assertThat(list.effectiveRule(j("a/hidden"))).isEmpty();
        assertThat(list.match(j("a/hidden"))).isPresent();
        assertThat(list.allows(j("a/public"), Permission.STOP)).isTrue();
        assertThatThrownBy(() -> list.require(j("a/hidden"), Permission.READ, "job"))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(e.field()).isEqualTo("job");
                    // allowlist rules are managed under Agent -> Job access, not on the Jobs browser
                    assertThat(e.hint()).contains("grant 'read'").contains("(Agent -> Job access screen)")
                            .doesNotContain("Jobs screen");
                });
    }

    @Test
    void exclusionPrefixAlsoHidesTheItemItselfFromABroaderPrefix() {
        List<AllowRule> rules = List.of(
                AllowRule.of("a/**", true, true, true),
                AllowRule.exclude("a/secret/**"));
        for (List<AllowRule> order : List.of(rules, rules.reversed())) {
            Allowlist list = Allowlist.of(order);
            // a/secret is the folder/job the exclusion is rooted at: no longer reachable through a/**
            for (Permission p : Permission.values()) {
                assertThat(list.allows(j("a/secret"), p)).as(p.name()).isFalse();
                assertThat(list.allows(j("a/secret/x"), p)).as(p.name()).isFalse();
            }
            assertThat(list.effectiveRule(j("a/secret"))).isEmpty();
            assertThat(list.match(j("a/secret")).orElseThrow().pattern()).isEqualTo("a/secret/**");
            // siblings with the same name prefix are not affected
            assertThat(list.allows(j("a/secretive"), Permission.READ)).isTrue();
            assertThat(list.allows(j("a/secret2/x"), Permission.READ)).isTrue();
            assertThat(list.allows(j("a/b"), Permission.TRIGGER)).isTrue();
        }
        // an exact rule for the item still wins (B1: exact beats prefix)
        Allowlist exact = Allowlist.of(List.of(AllowRule.of("a/**", true, true, true), AllowRule.exclude("a/secret/**"),
                AllowRule.of("a/secret", true, false, false)));
        assertThat(exact.allows(j("a/secret"), Permission.READ)).isTrue();
        assertThat(exact.allows(j("a/secret"), Permission.TRIGGER)).isFalse();
        assertThat(exact.allows(j("a/secret/x"), Permission.READ)).isFalse();
        // a prefix rule WITH read keeps B1: it covers descendants only, the item itself stays with the broader rule
        Allowlist granting = Allowlist.of(List.of(AllowRule.of("a/**", true, true, true), AllowRule.of("a/b/**", true, false, false)));
        assertThat(granting.allows(j("a/b"), Permission.TRIGGER)).isTrue();
        assertThat(granting.allows(j("a/b/c"), Permission.TRIGGER)).isFalse();
        // without a broader prefix the exclusion changes nothing for the item
        Allowlist alone = Allowlist.of(List.of(AllowRule.exclude("a/secret/**")));
        assertThat(alone.allows(j("a/secret"), Permission.READ)).isFalse();
    }

    @Test
    void prefixCoversDescendantsOnlyNotTheFolderItself() {
        Allowlist list = Allowlist.of(List.of(AllowRule.of("a/b/**", true, false, false)));
        assertThat(list.allows(j("a/b"), Permission.READ)).isFalse();
        assertThat(list.allows(j("a/b/c"), Permission.READ)).isTrue();
        assertThat(list.allows(j("a/bc/d"), Permission.READ)).isFalse();
        assertThat(list.visibility(j("a/b"))).isEqualTo(Allowlist.Visibility.NAVIGATION);
        assertThat(list.visibility(j("a"))).isEqualTo(Allowlist.Visibility.NAVIGATION);
        assertThat(list.visibility(j("x"))).isEqualTo(Allowlist.Visibility.HIDDEN);
        assertThat(list.canList(Optional.of(j("a/b")))).isTrue();
        assertThat(list.canList(Optional.of(j("x")))).isFalse();
        assertThat(list.canList(Optional.empty())).isTrue();
    }

    @Test
    void navigationFoldersForExactRules() {
        Allowlist list = Allowlist.of(List.of(
                AllowRule.of("p/q/job", true, false, false),
                AllowRule.exclude("z/**"),
                AllowRule.exclude("z/y")));
        assertThat(list.isNavigationFolder(j("p"))).isTrue();
        assertThat(list.isNavigationFolder(j("p/q"))).isTrue();
        assertThat(list.isNavigationFolder(j("p/q/job"))).isFalse();
        assertThat(list.visibility(j("p/q/job"))).isEqualTo(Allowlist.Visibility.READABLE);
        // exclusion rules never create navigation nodes
        assertThat(list.isNavigationFolder(j("z"))).isFalse();
        assertThat(list.visibility(j("P"))).isEqualTo(Allowlist.Visibility.HIDDEN);
    }

    @Test
    void caseSensitiveMatching() {
        Allowlist list = Allowlist.of(List.of(AllowRule.of("Team/**", true, false, false)));
        assertThat(list.allows(j("team/app"), Permission.READ)).isFalse();
        assertThat(list.allows(j("Team/app"), Permission.READ)).isTrue();
    }

    @Test
    void percentEncodedSlashIsNotAFolderSeparator() {
        Allowlist list = Allowlist.of(List.of(AllowRule.of("repo/feature/**", true, true, false)));
        assertThat(list.allows(j("repo/feature%2Flogin"), Permission.READ)).isFalse();
        Allowlist exact = Allowlist.of(List.of(AllowRule.of("repo/feature%2Flogin", true, false, false)));
        assertThat(exact.allows(j("repo/feature%2Flogin"), Permission.READ)).isTrue();
        assertThat(exact.allows(j("repo/feature/login"), Permission.READ)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/**", "a/*", "a/**/b", "*/b", "a*", "a/b**", "a/../b/**", "a//b", "", "a/**/**",
            "*", "***", "**/x", "**/**", " **", "** ", "**/", ".*", "^.*$", "a/.*"})
    void rejectsInvalidPatterns(String pattern) {
        // a bare "**" was rejected before decision B8; every other wildcard form still is
        assertThatThrownBy(() -> AllowRule.of(pattern, true, false, false))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(e.field()).isEqualTo("pattern");
                });
        assertThatThrownBy(() -> AllowRule.exclude(pattern)).isInstanceOf(GatewayException.class);
    }

    // ------------------------------------------------------------------------------------- "**" (decision B8)

    @Test
    void bareDoubleStarIsAcceptedAsTheLeastSpecificPrefix() {
        AllowRule all = AllowRule.of("**", true, false, false);
        assertThat(all.isAllJobs()).isTrue();
        assertThat(all.isPrefix()).isTrue();
        assertThat(all.isExact()).isFalse();
        assertThat(all.specificity()).isZero();
        assertThat(AllowRule.of("a/**", true, false, false).specificity()).isEqualTo(1);
        assertThat(AllowRule.of("a", true, false, false).specificity()).isEqualTo(Integer.MAX_VALUE);
        assertThat(AllowRule.of("a/**", true, false, false).isAllJobs()).isFalse();
        assertThatThrownBy(all::base).isInstanceOf(IllegalStateException.class);
        assertThat(AllowRule.exclude("**").isAllJobs()).isTrue();
    }

    @Test
    void doubleStarCoversJobsAtAnyDepth() {
        Allowlist list = Allowlist.of(List.of(AllowRule.of("**", true, true, false)));
        for (String job : List.of("top", "a/b", "a/b/c/d/e", "repo/feature%2Flogin")) {
            assertThat(list.allows(j(job), Permission.READ)).as(job).isTrue();
            assertThat(list.allows(j(job), Permission.TRIGGER)).as(job).isTrue();
            assertThat(list.allows(j(job), Permission.STOP)).as(job).isFalse();
            assertThat(list.match(j(job)).orElseThrow().pattern()).isEqualTo("**");
            assertThat(list.visibility(j(job))).isEqualTo(Allowlist.Visibility.READABLE);
        }
        assertThat(list.canList(Optional.empty())).isTrue();
        assertThat(list.canList(Optional.of(j("a")))).isTrue();
        assertThat(list.isNavigationFolder(j("a"))).isFalse(); // readable itself, not a navigation node
    }

    @Test
    void moreSpecificHideRulesStillWinOverDoubleStar() {
        List<AllowRule> rules = List.of(
                AllowRule.of("**", true, true, true),
                AllowRule.exclude("a/secret/**"),
                AllowRule.exclude("a/hidden"),
                AllowRule.exclude("top-secret"));
        for (List<AllowRule> order : List.of(rules, rules.reversed())) {
            Allowlist list = Allowlist.of(order);
            for (Permission p : Permission.values()) {
                // B1 refinement: the exclusion prefix also hides the folder item a/secret itself
                assertThat(list.allows(j("a/secret"), p)).as(p.name()).isFalse();
                assertThat(list.allows(j("a/secret/x"), p)).as(p.name()).isFalse();
                assertThat(list.allows(j("a/secret/x/y"), p)).as(p.name()).isFalse();
                assertThat(list.allows(j("a/hidden"), p)).as(p.name()).isFalse();
                assertThat(list.allows(j("top-secret"), p)).as(p.name()).isFalse();
            }
            assertThat(list.match(j("a/secret")).orElseThrow().pattern()).isEqualTo("a/secret/**");
            assertThat(list.visibility(j("a/secret"))).isEqualTo(Allowlist.Visibility.HIDDEN);
            assertThat(list.visibility(j("a/secret/x"))).isEqualTo(Allowlist.Visibility.HIDDEN);
            assertThat(list.visibility(j("a/hidden"))).isEqualTo(Allowlist.Visibility.HIDDEN);
            assertThat(list.canList(Optional.of(j("a/secret")))).isFalse();
            assertThatThrownBy(() -> list.require(j("a/secret/x"), Permission.READ, "job"))
                    .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));
            // neighbours stay with "**"
            assertThat(list.allows(j("a"), Permission.READ)).isTrue();
            assertThat(list.allows(j("a/secretive"), Permission.STOP)).isTrue();
            assertThat(list.allows(j("a/secret2/x"), Permission.TRIGGER)).isTrue();
            assertThat(list.allows(j("top"), Permission.TRIGGER)).isTrue();
        }
    }

    @Test
    void hideDoubleStarWithNarrowerAllowRules() {
        Allowlist list = Allowlist.of(List.of(AllowRule.exclude("**"), AllowRule.of("a/**", true, false, false)));
        assertThat(list.allows(j("a/x"), Permission.READ)).isTrue();
        assertThat(list.allows(j("b"), Permission.READ)).isFalse();
        assertThat(list.allows(j("a"), Permission.READ)).isFalse();
        assertThat(list.visibility(j("a"))).isEqualTo(Allowlist.Visibility.NAVIGATION);
        assertThat(list.visibility(j("b"))).isEqualTo(Allowlist.Visibility.HIDDEN);
        assertThat(list.canList(Optional.of(j("b")))).isFalse();
    }

    @Test
    void moreSpecificRuleWithFewerRightsWinsOverDoubleStar() {
        List<AllowRule> rules = List.of(
                AllowRule.of("**", true, true, true),
                AllowRule.of("a/**", true, false, false),
                AllowRule.of("b/job", true, false, false));
        for (List<AllowRule> order : List.of(rules, rules.reversed())) {
            Allowlist list = Allowlist.of(order);
            assertThat(list.allows(j("a/x"), Permission.READ)).isTrue();
            assertThat(list.allows(j("a/x"), Permission.TRIGGER)).isFalse();
            assertThat(list.allows(j("a/x/y"), Permission.STOP)).isFalse();
            assertThat(list.allows(j("b/job"), Permission.TRIGGER)).isFalse();
            // the folder item a itself stays with "**" (a readable prefix does not cover its folder, B1)
            assertThat(list.allows(j("a"), Permission.TRIGGER)).isTrue();
            assertThat(list.allows(j("b/other"), Permission.TRIGGER)).isTrue();
        }
    }

    @Test
    void ruleSupersededByKnowsDoubleStar() {
        AllowRule all = new AllowRule("**", true, false, false, Map.of("ENV", List.of("dev")), "");
        Allowlist list = Allowlist.of(List.of(all, AllowRule.of("a/**", true, true, false)));
        assertThat(list.ruleSupersededBy(AllowRule.of("b/**", true, true, false))).contains(all);
        assertThat(list.ruleSupersededBy(AllowRule.of("a/b/**", true, true, false)).orElseThrow().pattern()).isEqualTo("a/**");
        assertThat(list.ruleSupersededBy(AllowRule.of("top", true, true, false))).contains(all);
        assertThat(list.ruleSupersededBy(AllowRule.of("**", true, true, false))).isEmpty();
    }

    @Test
    void triggerAndStopRequireRead() {
        assertThatThrownBy(() -> AllowRule.of("a", false, true, false)).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> AllowRule.of("a", false, false, true)).isInstanceOf(GatewayException.class);
        assertThat(AllowRule.of("a", true, true, true).grants(Permission.STOP)).isTrue();
    }

    @Test
    void validatesParameterConstraints() {
        AllowRule rule = new AllowRule("a", true, true, false, Map.of("ENV", List.of("dev", "staging", "dev")), null);
        assertThat(rule.parameterConstraints().get("ENV")).containsExactly("dev", "staging");
        assertThat(rule.note()).isEmpty();
        assertThatThrownBy(() -> new AllowRule("a", true, true, false, Map.of("ENV", List.of()), ""))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new AllowRule("a", true, true, false, Map.of(" ", List.of("x")), ""))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new AllowRule("a", true, true, false, Map.of("X", List.of("v".repeat(4097))), ""))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void limitsRuleCountAndDuplicates() {
        List<AllowRule> rules = new ArrayList<>();
        for (int i = 0; i < Allowlist.MAX_RULES; i++) {
            rules.add(AllowRule.of("job" + i, true, false, false));
        }
        assertThat(Allowlist.of(rules).rules()).hasSize(200);
        rules.add(AllowRule.of("one-more", true, false, false));
        assertThatThrownBy(() -> Allowlist.of(rules)).isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> Allowlist.of(List.of(AllowRule.of("a", true, false, false), AllowRule.exclude("a"))))
                .isInstanceOf(GatewayException.class);
    }
}
