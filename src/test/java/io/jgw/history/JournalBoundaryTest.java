package io.jgw.history;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.jgw.core.AgentPrincipal;
import io.jgw.core.AgentTokenVerifier;
import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.Permission;
import io.jgw.core.PolicyProvider;
import io.jgw.core.PolicySnapshot;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Acceptance criterion 10 and AGENTS.md §2 invariant 3, structurally: the journal is never a source of policy. {@code history} does not
 * touch any policy or authentication type, and its public read API returns display data only (rows, pages,
 * facets, decrypted details, availability, size usage, an export written as a file), so there is nothing web could use for an authorization decision.
 */
class JournalBoundaryTest {

    private static final JavaClasses HISTORY = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("io.jgw.history");

    @Test
    void historyNeverTouchesPolicyOrAuthTypes() {
        noClasses().should().dependOnClassesThat().belongToAnyOf(PolicyProvider.class, PolicySnapshot.class,
                        Allowlist.class, AllowRule.class, Permission.class, AgentTokenVerifier.class,
                        AgentPrincipal.class)
                .allowEmptyShould(false)
                .check(HISTORY);
    }

    @Test
    void publicQueryApiReturnsDisplayDataOnly() {
        Set<String> methods = Arrays.stream(JournalQueryService.class.getMethods())
                .filter(m -> !m.isDefault() && !Modifier.isStatic(m.getModifiers()))
                .map(m -> m.getName() + "->" + m.getReturnType().getSimpleName())
                .collect(Collectors.toSet());
        // export writes display rows to a file (its result is a count); usage is display data; the settings
        // notification only queues a retention run
        assertThat(methods).containsExactlyInAnyOrder("search->JournalPage", "details->JournalDetails",
                "facets->JournalFacets", "availability->JournalAvailability", "lossStats->JournalLossStats",
                "export->JournalExportResult", "usage->JournalUsage", "retentionSettingsChanged->void");

        Set<String> publicOnImpl = Arrays.stream(SqliteJournal.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()))
                .map(Method::getName).collect(Collectors.toSet());
        assertThat(publicOnImpl).containsExactlyInAnyOrder("record", "search", "details", "facets", "availability", "lossStats",
                "export", "usage", "retentionSettingsChanged", "onLock", "onUnlock", "close");
    }
}
