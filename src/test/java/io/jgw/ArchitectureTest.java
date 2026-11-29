package io.jgw;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Package boundaries (AGENTS.md §3). */
@AnalyzeClasses(packages = "io.jgw", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String CORE = "io.jgw.core..";
    private static final String VAULT = "io.jgw.vault..";
    private static final String JENKINS = "io.jgw.jenkins..";
    private static final String HISTORY = "io.jgw.history..";
    private static final String BATCH = "io.jgw.batch..";
    private static final String WEB = "io.jgw.web..";
    private static final String ROOT = "io.jgw";

    /** core is plain Java: only JDK (java.*, javax.crypto) and itself. No Spring, servlet or Jackson. */
    @ArchTest
    static final ArchRule coreIsPlainJava = classes().that().resideInAPackage(CORE)
            .should().onlyDependOnClassesThat().resideInAnyPackage(CORE, "java..", "javax.crypto..")
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule vaultDependsOnlyOnCore = noClasses().that().resideInAPackage(VAULT)
            .should().dependOnClassesThat().resideInAnyPackage(JENKINS, HISTORY, BATCH, WEB, ROOT)
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule historyDependsOnlyOnCore = noClasses().that().resideInAPackage(HISTORY)
            .should().dependOnClassesThat().resideInAnyPackage(VAULT, JENKINS, BATCH, WEB, ROOT)
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule jenkinsIsIndependent = noClasses().that().resideInAPackage(JENKINS)
            .should().dependOnClassesThat().resideInAnyPackage(VAULT, HISTORY, BATCH, WEB, ROOT)
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule batchDependsOnlyOnCore = noClasses().that().resideInAPackage(BATCH)
            .should().dependOnClassesThat().resideInAnyPackage(VAULT, JENKINS, HISTORY, WEB, ROOT)
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule onlyWebDependsOnWeb = noClasses().that().resideInAnyPackage(CORE, VAULT, JENKINS, HISTORY,
                    BATCH)
            .should().dependOnClassesThat().resideInAPackage(WEB)
            .allowEmptyShould(true);
}
