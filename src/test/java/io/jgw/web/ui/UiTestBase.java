package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.core.AllowRule;
import io.jgw.core.OperationCatalog;
import io.jgw.core.RiskClass;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultManager;
import io.jgw.vault.VaultStatus;
import io.jgw.vault.VaultView;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Full application with MockMvc (all servlet filters, including the Host filter, and both security chains). The
 * vault is the real one (production Argon2 cost) in a unique data directory per context; subclasses with the same
 * configuration share one context, so {@link #adminSession()} brings the vault into the needed state idempotently.
 */
@SpringBootTest(properties = {"gateway.data-dir=build/test-data/ui-${random.uuid}", "jgw.test.manual-tracking=true"})
@AutoConfigureMockMvc
abstract class UiTestBase {

    static final String HOST = "127.0.0.1:8090";
    static final String PASSWORD = "correct horse battery staple";
    static final String JENKINS_TOKEN = "11aabbccddeeff00112233445566778899";

    /**
     * A fake Jenkins that accepts any credentials ({@code /whoAmI/api/json} answers "authenticated"): saving the
     * Jenkins connection runs a connection test first and refuses to save when it fails (decision E16).
     */
    static final FakeJenkins FAKE_JENKINS;

    /** A job whose name would be markup if it were not escaped. */
    static final String HOSTILE_JOB = "<svg_onload=alert(1)>";

    /**
     * Demo tree of {@link #FAKE_JENKINS} for the job browser: a folder {@code demo} (jobs {@code demo/app} and
     * {@code demo/deploy} with a credentials parameter), a job with a hostile name and a disabled job. The same JSON
     * answers the folder listing and the whole-tree index (the fake ignores the query).
     */
    static final String DEMO_ROOT = """
            {"_class":"hudson.model.Hudson","jobs":[
             {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"demo","fullName":"demo","jobs":[
               {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"app","fullName":"demo/app"},
               {"_class":"hudson.model.FreeStyleProject","name":"deploy","fullName":"demo/deploy"}]},
             {"_class":"hudson.model.FreeStyleProject","name":"%1$s","fullName":"%1$s","color":"blue","buildable":true,
              "lastBuild":{"number":5,"result":"SUCCESS","building":false,"timestamp":1700000000000}},
             {"_class":"hudson.model.FreeStyleProject","name":"top-job","fullName":"top-job","color":"disabled","buildable":false}]}"""
            .formatted(HOSTILE_JOB);
    static final String DEMO_FOLDER = """
            {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"demo","jobs":[
             {"_class":"org.jenkinsci.plugins.workflow.job.WorkflowJob","name":"app","fullName":"demo/app","color":"blue",
              "buildable":true,"lastBuild":{"number":12,"result":"FAILURE","building":false}},
             {"_class":"hudson.model.FreeStyleProject","name":"deploy","fullName":"demo/deploy","color":"blue","buildable":true,
              "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
               {"_class":"com.cloudbees.plugins.credentials.CredentialsParameterDefinition","name":"DEPLOY_CREDENTIALS",
                "type":"CredentialsParameterDefinition"}]}]}]}""";

    /** Definition of {@code demo/deploy} (credentials parameter); {@code demo/app} has no definition (not found). */
    static final String DEMO_DEPLOY = """
            {"_class":"hudson.model.FreeStyleProject","name":"deploy","fullName":"demo/deploy","buildable":true,
             "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
              {"_class":"com.cloudbees.plugins.credentials.CredentialsParameterDefinition","name":"DEPLOY_CREDENTIALS",
               "type":"CredentialsParameterDefinition"}]}]}""";
    /** Definition of the disabled job {@code top-job}. */
    static final String DEMO_TOP_JOB = """
            {"_class":"hudson.model.FreeStyleProject","name":"top-job","fullName":"top-job","buildable":false}""";

    static {
        FAKE_JENKINS = startFakeJenkins();
    }

    private static FakeJenkins startFakeJenkins() {
        try {
            return FakeJenkins.http().json("/whoAmI/api/json",
                    "{\"name\":\"gateway-test\",\"authenticated\":true,\"anonymous\":false}")
                    .json("/api/json", DEMO_ROOT).json("/job/demo/api/json", DEMO_FOLDER)
                    .json("/job/demo/job/deploy/api/json", DEMO_DEPLOY).json("/job/top-job/api/json", DEMO_TOP_JOB);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Base URL of {@link #FAKE_JENKINS} with a trailing slash, e.g. {@code http://127.0.0.1:41234/}. */
    static String fakeJenkinsUrl() {
        return FAKE_JENKINS.baseUrl() + "/";
    }

    /** Every GET screen that needs an admin session. */
    static final List<String> ADMIN_PAGES = List.of("/", "/settings/jenkins", "/agent/operations", "/agent/access",
            "/agent/access/edit?pattern=x", "/agent/tokens", "/history", "/history/details?id=1", "/agent/guide",
            "/settings", "/settings/display", "/settings/batches", "/settings/journal", "/launch?cart=true", "/batches",
            "/templates", "/templates/new");

    @Autowired
    MockMvc mvc;
    @Autowired
    VaultAdminService vault;
    @Autowired
    VaultManager vaultManager;

    @Autowired
    JenkinsController jenkinsController;
    @Autowired
    UiJournal uiJournal;
    @Autowired
    AdminSessions adminSessions;

    @BeforeEach
    void resetAttemptLimiter() {
        // The vault allows 10 setup/unlock/sign-in and 10 re-entry attempts per minute; tests make more than that.
        for (String field : List.of("signInLimiter", "reentryLimiter")) {
            Object limiter = ReflectionTestUtils.getField(vaultManager, field);
            Deque<?> attempts = (Deque<?>) ReflectionTestUtils.getField(limiter, "attempts");
            synchronized (limiter) {
                attempts.clear();
            }
        }
        jenkinsController.testLimiter.reset();
        uiJournal.resetAnonymousWindow();
    }

    /** The mitigations of the open risk G2 that the Setup and Unlock pages must show (AGENTS.md §0). */
    static void assertPageIdentityNote(String html) {
        assertThat(html.replaceAll("\\s+", " "))
                .contains("This page cannot prove that it is the real gateway.")
                .contains("http://127.0.0.1:8090/")
                .contains("docker compose ps")
                .contains("Stop agent sessions while the gateway is down")
                .contains("nc -l 8090")
                .contains("python3 -m http.server 8090")
                .contains("End that agent session and check that port 8090 is free before you start the gateway.");
    }

    static final String FIXTURE_RULE = "fixture/**";
    static final String FIXTURE_TOKEN = "fixture-token";

    /** One policy-changing form per route, with otherwise valid parameters (password and revision added per test). */
    Map<String, Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder>> policyForms() {
        VaultView v = view();
        String tokenId = v.agentTokens().stream().filter(t -> t.name().equals(FIXTURE_TOKEN)).findFirst().orElseThrow().id();
        Map<String, Function<MockHttpServletRequestBuilder, MockHttpServletRequestBuilder>> forms = new LinkedHashMap<>();
        forms.put("/settings/jenkins", b -> b.param("url", fakeJenkinsUrl()).param("username", "u")
                .param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true"));
        forms.put("/settings/jenkins/browser-url", b -> b.param("browserUrl", "https://jenkins.example.com/"));
        forms.put("/agent/operations/toggle", b -> b.param("operationId", "builds.stop").param("enabled", "true"));
        forms.put("/agent/operations/bulk", b -> b.param("operationIds", "jobs.list", "me.get").param("group", "READ")
                .param("enabled", "true"));
        forms.put("/agent/operations/disable-all", b -> b);
        forms.put("/agent/access/add", b -> b.param("pattern", "other/**").param("read", "true"));
        forms.put("/agent/access/update", b -> b.param("existingPattern", FIXTURE_RULE).param("pattern", FIXTURE_RULE)
                .param("read", "true").param("trigger", "true"));
        forms.put("/agent/access/delete", b -> b.param("pattern", FIXTURE_RULE));
        forms.put("/agent/access/grant", b -> b.param("job", "other/app").param("need", "trigger").param("option", "exact"));
        forms.put("/agent/tokens/create", b -> b.param("name", "another").param("dockerConfirmed", "true"));
        forms.put("/agent/tokens/revoke", b -> b.param("tokenId", tokenId));
        Map<String, String> limits = new LinkedHashMap<>();
        for (LimitsForm.Row row : LimitsForm.ROWS) {
            limits.put(row.name(), Long.toString(row.def()));
        }
        limits.put(LimitsForm.LAUNCH_WINDOW.name(), Long.toString(LimitsForm.LAUNCH_WINDOW.def()));
        limits.put("pageSize", "77");
        forms.put("/settings/limits", b -> {
            limits.forEach(b::param);
            return b;
        });
        forms.put("/settings/journal", b -> b.param("journalRetention", "DAYS_90").param("journalMaxMiB", "2048"));
        return Collections.unmodifiableMap(forms);
    }

    void ensureFixtures() throws Exception {
        ensureUnlocked();
        if (view().rules().stream().noneMatch(r -> r.pattern().equals(FIXTURE_RULE))) {
            vault.addRule(PASSWORD.toCharArray(), revision(), AllowRule.of(FIXTURE_RULE, true, false, false));
        }
        if (view().agentTokens().stream().noneMatch(t -> t.name().equals(FIXTURE_TOKEN))) {
            vault.createAgentToken(PASSWORD.toCharArray(), revision(), FIXTURE_TOKEN, null, true);
        }
    }

    static Stream<Arguments> allPostRoutes() {
        return Stream.of("/setup", "/unlock", "/lock", "/logout", "/settings/jenkins", "/settings/jenkins/test",
                "/settings/jenkins/browser-url", "/agent/operations/toggle", "/agent/operations/bulk", "/agent/operations/disable-all", "/agent/access/add", "/agent/access/update",
                "/agent/access/delete", "/agent/tokens/create", "/agent/tokens/revoke", "/settings/limits",
                "/settings/password",
                "/settings/display/save", "/settings/display/forget", "/cart/add", "/cart/remove", "/cart/duplicate",
                "/cart/clear", "/launch", "/launch-window/end", "/settings/batches", "/batches/{number}/stop",
                "/batches/{number}/rerun", "/batches/{number}/launch", "/batches/{number}/delete", "/batches/{number}/archive",
                "/agent/access/grant", "/settings/journal",
                "/templates/create", "/templates/{id}/delete")
                .map(Arguments::of);
    }


    static MockHttpServletRequestBuilder get(String path) {
        return MockMvcRequestBuilders.get(path).header("Host", HOST);
    }

    /** A POST to {@code path}; a route pattern's {@code {number}} becomes batch 1 and {@code {id}} template 1. */
    static MockHttpServletRequestBuilder post(String path) {
        return MockMvcRequestBuilders.post(path.replace("{number}", "1").replace("{id}", "1")).header("Host", HOST);
    }

    /** Sets up (first time) or unlocks the vault directly through the service. */
    void ensureUnlocked() throws Exception {
        if (vault.status() == VaultStatus.UNINITIALIZED) {
            char[] code = Files.readString(vault.setupCodeFile(), StandardCharsets.US_ASCII).strip().toCharArray();
            vault.setup(code, PASSWORD.toCharArray(), true);
        } else if (vault.status() == VaultStatus.LOCKED) {
            vault.unlock(PASSWORD.toCharArray());
        }
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
    }

    /** A fresh admin session, signed in through the real unlock form (one password verification). */
    MockHttpSession adminSession() throws Exception {
        ensureUnlocked();
        MvcResult r = mvc.perform(post("/unlock").with(csrf()).param("masterPassword", PASSWORD)).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(302);
        MockHttpSession session = (MockHttpSession) r.getRequest().getSession(false);
        assertThat(session).isNotNull();
        return session;
    }

    long revision() {
        return vault.view().revision();
    }

    /**
     * Enables or disables operations of both risk classes: one bulk change per class, as the vault requires
     * (decision E25).
     */
    void setOperations(Collection<String> ids, boolean enabled) {
        for (RiskClass group : RiskClass.values()) {
            List<String> part = ids.stream().filter(id -> OperationCatalog.get(id).riskClass() == group).toList();
            if (!part.isEmpty()) {
                vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), group, part, enabled);
            }
        }
    }

    VaultView view() {
        return vault.view();
    }

    String page(MockHttpSession session, String path) throws Exception {
        MvcResult r = mvc.perform(get(path).session(session)).andReturn();
        assertThat(r.getResponse().getStatus()).as(path).isEqualTo(200);
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    static String body(MvcResult r) throws Exception {
        return r.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static final Pattern ANCHOR_LINK = Pattern.compile("href=\"(/[^\"#]*)#([^\"]+)\"");

    /**
     * A message that names a blocking setting links to it (AGENTS.md section 8): {@code html} contains a link to
     * {@code path#anchor}, and the page at {@code path} has an element with that id. Fails when either side renames it.
     */
    void assertLinksToSetting(MockHttpSession session, String html, String path, String anchor) throws Exception {
        assertThat(html).contains("href=\"" + path + "#" + anchor + "\"");
        assertThat(page(session, path)).as(path + " must have id " + anchor).contains("id=\"" + anchor + "\"");
    }

    /** Every in-page anchor link in {@code html} ({@code href="/path#id"}) points to an id that exists on that page. */
    void assertAnchorLinksResolve(MockHttpSession session, String html) throws Exception {
        Matcher m = ANCHOR_LINK.matcher(html);
        while (m.find()) {
            assertThat(page(session, m.group(1))).as(m.group() + " must resolve").contains("id=\"" + m.group(2) + "\"");
        }
    }

    // ------------------------------------------------------------------ HTML checks

    private static final Pattern INLINE_SCRIPT = Pattern.compile("<script(?![^>]*\\bsrc\\s*=)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern STYLE_ELEMENT = Pattern.compile("<style[\\s>]", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG = Pattern.compile("<[a-zA-Z][^>]*>");
    private static final Pattern STYLE_ATTR = Pattern.compile("\\sstyle\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern HANDLER_ATTR = Pattern.compile("\\son[a-z]+\\s*=", Pattern.CASE_INSENSITIVE);
    private static final Pattern JS_URL = Pattern.compile("(href|src|action)\\s*=\\s*\"\\s*javascript:", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXTERNAL_URL = Pattern.compile(
            "(href|src|action|formaction|hx-get|hx-post)\\s*=\\s*\"\\s*(https?:)?//", Pattern.CASE_INSENSITIVE);
    private static final Pattern JENKINS_LINK = Pattern.compile("^<a\\s[^>]*\\bhref\\s*=\\s*\"https?://",
            Pattern.CASE_INSENSITIVE);

    /** The copyable prompt for the agent's own Docker check, with the note that its verdict is not proof. */
    static void assertDockerCheckPrompt(String html) {
        assertThat(html).contains("data-copy-target=\"docker-check-prompt\"").contains("id=\"docker-check-prompt\"")
                .contains("VERDICT: NO DOCKER ACCESS").contains("VERDICT: DOCKER ACCESS")
                .contains("The verdict is the agent's own report, not proof.");
    }

    /**
     * No inline script, inline style, event handler attribute or external asset (CSP default-src 'self'). The only
     * external URL allowed is the {@code href} of a plain link to Jenkins (decision H3), and only when the link opens
     * in a new tab with {@code rel="noopener noreferrer"} and carries no other external URL.
     */
    static void assertCspClean(String html, String what) {
        assertThat(INLINE_SCRIPT.matcher(html).find()).as(what + ": inline <script>").isFalse();
        assertThat(STYLE_ELEMENT.matcher(html).find()).as(what + ": <style>").isFalse();
        assertThat(JS_URL.matcher(html).find()).as(what + ": javascript: URL").isFalse();
        Matcher tags = TAG.matcher(html);
        while (tags.find()) {
            String tag = tags.group();
            assertThat(STYLE_ATTR.matcher(tag).find()).as(what + ": style attribute in " + tag).isFalse();
            assertThat(HANDLER_ATTR.matcher(tag).find()).as(what + ": event handler in " + tag).isFalse();
            long external = EXTERNAL_URL.matcher(tag).results().count();
            if (external > 0) {
                assertThat(external == 1 && JENKINS_LINK.matcher(tag).find() && tag.contains("target=\"_blank\"")
                        && tag.contains("rel=\"noopener noreferrer\"")).as(what + ": external URL in " + tag).isTrue();
            }
        }
        // and none outside a complete tag
        assertThat(EXTERNAL_URL.matcher(TAG.matcher(html).replaceAll("")).find()).as(what + ": external URL").isFalse();
    }
}
