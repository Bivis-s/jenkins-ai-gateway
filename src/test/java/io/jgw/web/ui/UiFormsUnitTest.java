package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;

/** Plain unit tests of the UI's form helpers. */
class UiFormsUnitTest {

    // ------------------------------------------------------------------ parameter constraints

    @Test
    void constraintsParseTheDocumentedSyntax() {
        Map<String, List<String>> m = ParameterConstraintsFormat.parse("""
                # comment
                ENV = dev, staging ,prod

                MSG=a\\,b,c\\\\d
                EMPTY=
                WITH_EMPTY=x,
                """);
        assertThat(m).containsExactly(
                Map.entry("ENV", List.of("dev", "staging", "prod")),
                Map.entry("MSG", List.of("a,b", "c\\d")),
                Map.entry("EMPTY", List.of("")),
                Map.entry("WITH_EMPTY", List.of("x", "")));
        assertThat(ParameterConstraintsFormat.parse("  \n ")).isEmpty();
        assertThat(ParameterConstraintsFormat.parse(null)).isEmpty();
    }

    @Test
    void constraintsRoundTrip() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("ENV", List.of("dev", "staging"));
        m.put("MSG", List.of("a,b", "c\\d", ""));
        m.put("ONE", List.of("x=y"));
        String text = ParameterConstraintsFormat.format(m);
        assertThat(text).isEqualTo("ENV=dev,staging\nMSG=a\\,b,c\\\\d,\nONE=x=y");
        assertThat(ParameterConstraintsFormat.parse(text)).isEqualTo(m);
        assertThat(ParameterConstraintsFormat.format(Map.of())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOVALUE", "=a,b", "A=1\nA=2", "A=x\\", "A=\\n"})
    void invalidConstraintsAreFieldErrorsWithLineNumbers(String text) {
        assertThatThrownBy(() -> ParameterConstraintsFormat.parse(text))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.field()).isEqualTo("parameterConstraints");
                    assertThat(e.getMessage()).startsWith("Parameter constraints, line ");
                });
    }

    // ------------------------------------------------------------------ limits

    @Test
    void limitsFormRoundTripsTheDefaultsInDisplayUnits() {
        Limits defaults = Limits.defaults();
        Map<String, String> form = new HashMap<>();
        for (LimitsForm.Row row : LimitsForm.ROWS) {
            form.put(row.name(), Long.toString(row.value(defaults)));
            assertThat(row.value(defaults)).isEqualTo(row.def());
        }
        assertThat(LimitsForm.parse(form)).isEqualTo(defaults);
        assertThat(LimitsForm.ROWS).extracting(LimitsForm.Row::name).doesNotHaveDuplicates().hasSize(15);
        LimitsForm.Row artifact = LimitsForm.ROWS.stream().filter(r -> r.name().equals("artifactMaxBytes")).findFirst().orElseThrow();
        assertThat(artifact.unit()).isEqualTo("MiB");
        assertThat(artifact.min()).isEqualTo(1);
        assertThat(artifact.max()).isEqualTo(4096);
        form.put("artifactMaxBytes", "4096");
        form.put("artifactDownloadTimeoutSeconds", "60");
        Limits max = LimitsForm.parse(form);
        assertThat(max.artifactMaxBytes()).isEqualTo(4 * Limits.GIB);
        assertThat(max.artifactDownloadTimeoutSeconds()).isEqualTo(3600);
    }

    /**
     * The scope of every limit, as found in the code paths that read it: the hourly windows, the draft count, the page
     * size, the log scan and the artifact download time (artifacts.download, logs.download) are read only by agent calls; the timeouts, the concurrency
     * slots, the log chunk (stage log page), the artifact size and both archive limits (archives in the UI and
     * batches.download) and the batch size (cart, launch form, templates) also by the UI; the launch confirmation
     * window only by the UI.
     */
    @Test
    void everyLimitRowHasAScopeAndAHelpText() {
        Map<String, LimitsForm.Scope> expected = Map.ofEntries(
                Map.entry("connectTimeoutSeconds", LimitsForm.Scope.BOTH),
                Map.entry("operationTimeoutSeconds", LimitsForm.Scope.BOTH),
                Map.entry("triggersPerHour", LimitsForm.Scope.AGENT),
                Map.entry("stopsPerHour", LimitsForm.Scope.AGENT),
                Map.entry("maxConcurrentOperations", LimitsForm.Scope.BOTH),
                Map.entry("maxConcurrentDownloads", LimitsForm.Scope.BOTH),
                Map.entry("logChunkBytes", LimitsForm.Scope.BOTH),
                Map.entry("logScanBytes", LimitsForm.Scope.AGENT),
                Map.entry("artifactMaxBytes", LimitsForm.Scope.BOTH),
                Map.entry("artifactDownloadTimeoutSeconds", LimitsForm.Scope.AGENT),
                Map.entry("pageSize", LimitsForm.Scope.AGENT),
                Map.entry("maxBatchRuns", LimitsForm.Scope.BOTH),
                Map.entry("draftsPerToken", LimitsForm.Scope.AGENT),
                Map.entry("archiveMaxBytes", LimitsForm.Scope.BOTH),
                Map.entry("archiveDownloadTimeoutSeconds", LimitsForm.Scope.BOTH),
                Map.entry("launchConfirmWindowMinutes", LimitsForm.Scope.UI));
        List<LimitsForm.Row> all = new java.util.ArrayList<>(LimitsForm.ROWS);
        all.add(LimitsForm.LAUNCH_WINDOW);
        assertThat(all).extracting(LimitsForm.Row::name).containsExactlyInAnyOrderElementsOf(expected.keySet());
        for (LimitsForm.Row row : all) {
            assertThat(row.scope()).as(row.name()).isEqualTo(expected.get(row.name()));
            assertThat(row.scope().agent() || row.scope().ui()).as(row.name()).isTrue();
            assertThat(row.help()).as(row.name()).isNotBlank().doesNotContain("<").doesNotContain("\n");
        }
        assertThat(LimitsForm.Scope.AGENT.agent()).isTrue();
        assertThat(LimitsForm.Scope.AGENT.ui()).isFalse();
        assertThat(LimitsForm.Scope.UI.agent()).isFalse();
        assertThat(LimitsForm.Scope.UI.ui()).isTrue();
        assertThat(LimitsForm.Scope.BOTH.agent()).isTrue();
        assertThat(LimitsForm.Scope.BOTH.ui()).isTrue();
        assertThat(LimitsForm.LAUNCH_WINDOW.help()).contains("0 asks for it every time");

        // logs.download (decision D11) is bounded by the artifact limits and takes a download slot
        for (String name : List.of("artifactMaxBytes", "artifactDownloadTimeoutSeconds", "maxConcurrentDownloads")) {
            LimitsForm.Row row = all.stream().filter(r -> r.name().equals(name)).findFirst().orElseThrow();
            assertThat(row.help()).as(name).contains("logs.download").contains("artifacts.download");
        }
        assertThat(all.stream().filter(r -> r.name().equals("logChunkBytes")).findFirst().orElseThrow().help())
                .contains("logs.download is not cut by it");

        LimitsForm.Row drafts = all.stream().filter(r -> r.name().equals("draftsPerToken")).findFirst().orElseThrow();
        assertThat(drafts.label()).isEqualTo("Unlaunched agent drafts per token");
        assertThat(drafts.unit()).isEqualTo("drafts");
        // decision C26: drafts sent for review count against the same limit as the drafts of refused batches
        assertThat(drafts.help()).contains("batches.create").contains("batches.rerun").contains("batches.draft")
                .contains("both count here").contains("LIMIT_EXCEEDED and nothing is saved");
        assertThat(all.stream().filter(r -> r.name().equals("maxBatchRuns")).findFirst().orElseThrow().help())
                .contains("batches.draft");
    }

    @Test
    void aLimitRowCannotExistWithoutScopeOrHelp() {
        assertThatThrownBy(() -> new LimitsForm.Row("x", "X", "", LimitsForm.Scope.AGENT, " ", 1, 1, 2, 1, l -> 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LimitsForm.Row("x", "X", "", LimitsForm.Scope.AGENT, null, 1, 1, 2, 1, l -> 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LimitsForm.Row("x", "X", "", null, "Help.", 1, 1, 2, 1, l -> 0))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void limitsFormNamesTheDraftsLimitWithItsUnitInMessages() {
        Map<String, String> form = new HashMap<>();
        for (LimitsForm.Row row : LimitsForm.ROWS) {
            form.put(row.name(), Long.toString(row.def()));
        }
        form.put("draftsPerToken", "101");
        assertThatThrownBy(() -> LimitsForm.parse(form)).isInstanceOfSatisfying(GatewayException.class, e -> {
            assertThat(e.field()).isEqualTo("draftsPerToken");
            assertThat(e.getMessage()).isEqualTo("Unlaunched agent drafts per token must be between 1 and 100 drafts.");
        });
    }

    @Test
    void limitsFormRejectsOutOfRangeAndNonNumbers() {
        Map<String, String> form = new HashMap<>();
        for (LimitsForm.Row row : LimitsForm.ROWS) {
            form.put(row.name(), Long.toString(row.def()));
        }
        form.put("pageSize", "501");
        assertThatThrownBy(() -> LimitsForm.parse(form)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.field()).isEqualTo("pageSize"));
        form.put("pageSize", "abc");
        assertThatThrownBy(() -> LimitsForm.parse(form)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.field()).isEqualTo("pageSize"));
        form.put("pageSize", "50");
        form.put("maxConcurrentDownloads", "4");
        form.put("maxConcurrentOperations", "2");
        assertThatThrownBy(() -> LimitsForm.parse(form)).isInstanceOfSatisfying(GatewayException.class,
                e -> assertThat(e.field()).isEqualTo("maxConcurrentDownloads"));
    }

    // ------------------------------------------------------------------ redirects, expiry

    @ParameterizedTest
    @ValueSource(strings = {"//evil.example", "https://evil.example/", "/\\evil.example", "/agent/access?x=1", "/../jobs",
            "javascript:alert(1)", "", "/api/v1/help", "/unlock", "/jobs", "/operations", "/tokens", "/guide",
            "/jenkins", "/agent"})
    void onlyKnownScreensAreRedirectTargets(String next) {
        assertThat(LocalRedirects.safe(next)).isEqualTo("/");
    }

    @Test
    void knownScreensAreKept() {
        assertThat(LocalRedirects.safe("/agent/access")).isEqualTo("/agent/access");
        assertThat(LocalRedirects.safe(null)).isEqualTo("/");
    }

    /** {@code back} of the cart forms: anything that is not a known local page of this UI becomes {@code /}. */
    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example", "https://evil.example/", "http:/evil.example", "//evil.example",
            "//evil.example/", "///evil.example", "/\\evil.example", "\\\\evil.example", "/\\/evil.example",
            "/%2F%2Fevil.example", "/%2f%2fevil.example", "%2F%2Fevil.example", "/%5Cevil.example", "/%5C%5Cevil.example",
            "/%252F%252Fevil.example", "/./evil.example", "/../batches", "/batches/../evil", "/./", "/;//evil.example",
            "/batches/1//evil.example", "/?q=//evil.example", "/?q=a&next=//evil.example", "javascript:alert(1)",
            "data:text/html,x", " /", "/ ", "\t/", "/\t/evil.example", "/\r\nLocation: https://evil.example",
            "/?q=a\r\nSet-Cookie: x=1", "/?q=a%0d%0aSet-Cookie:%20x=1", "/?q=a%0aX", "/?q=%00", "/?q=a%7f",
            "/?q=%zz", "/?q=%", "/?q=%C3%28", "/?=x", "/?1q=x", "/?q x=1", "/#x", "/?q=a#frag", "/evil", "/cart/clear",
            "/cart/panel", "/browse", "/api/v1/help", "/unlock", "/batches/0", "/batches/x", "/batches/1/stop",
            "/batches/1/grid", "/history/export", "/launch/", "/settings/", "/BATCHES", "/batches?x=1&y=\u00e9",
            "/\u2215\u2215evil.example", "\uff0f\uff0fevil.example", "launch", "home", ""})
    void anUnknownOrUnsafeBackIsTheHomeScreen(String back) {
        assertThat(LocalRedirects.page(back)).isEqualTo(LocalRedirects.HOME);
        assertThat(LocalRedirects.page(back).url()).isEqualTo("/");
    }

    @Test
    void anOverLongBackOrTooManyParametersIsTheHomeScreen() {
        String ok = "/?q=" + "a".repeat(LocalRedirects.MAX_PAGE_LENGTH - 4);
        assertThat(LocalRedirects.page(ok).url()).isEqualTo(ok);
        assertThat(LocalRedirects.page(ok + "a").url()).isEqualTo("/");
        assertThat(LocalRedirects.page("/?q=" + "a".repeat(100_000)).url()).isEqualTo("/");
        String many = "/batches?" + "a=1&".repeat(LocalRedirects.MAX_PARAMS) + "a=1";
        assertThat(LocalRedirects.page(many).url()).isEqualTo("/");
        assertThat(LocalRedirects.page(null).url()).isEqualTo("/");
        assertThat(LocalRedirects.page(null, "q=x").url()).isEqualTo("/");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/|/", "/?folder=demo|/?folder=demo", "/?folder=|/?folder=", "/?folder=demo&asAgent=true|/?folder=demo&asAgent=true",
            "/?folder=team%2Fapp|/?folder=team%2Fapp", "/?folder=team/app|/?folder=team%2Fapp",
            "/?q=a+b|/?q=a%20b", "/?q=%3Cscript%3E|/?q=%3Cscript%3E", "/?q=a?b|/?q=a%3Fb", "/?q=x%26next%3D1|/?q=x%26next%3D1",
            "/?q=%2F%2Fevil.example|/?q=%2F%2Fevil.example", "/?q=%C3%A9|/?q=%C3%A9", "/?q|/?q=",
            "/launch?cart=1|/launch?cart=1", "/launch?cart=true|/launch?cart=true", "/batches|/batches",
            "/batches/42|/batches/42", "/batches/42/rerun?scope=failed|/batches/42/rerun?scope=failed",
            "/templates/new?from=cart|/templates/new?from=cart", "/history?op=builds.trigger&page=2|/history?op=builds.trigger&page=2",
            "/settings/batches|/settings/batches", "/agent/access/edit?pattern=team/**|/agent/access/edit?pattern=team%2F%2A%2A"})
    void aKnownPageKeepsItsPathAndAReEncodedQuery(String back, String expected) {
        LocalRedirects.Page page = LocalRedirects.page(back);
        assertThat(page.url()).isEqualTo(expected);
        assertThat(page.url()).doesNotContain("//").doesNotContain("\\").startsWith("/");
        // the result is a fixed point: validating it again changes nothing
        assertThat(LocalRedirects.page(page.url())).isEqualTo(page);
    }

    @Test
    void theQueryOfAPageIsReadableAndTheCartPagesAreRecognized() {
        LocalRedirects.Page page = LocalRedirects.page("/?folder=demo&q=a+b");
        assertThat(page.param("folder")).contains("demo");
        assertThat(page.param("q")).contains("a b");
        assertThat(page.param("none")).isEmpty();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/launch?cart=1"))).isTrue();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/launch?cart=TRUE"))).isTrue();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/templates/new?from=cart"))).isTrue();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/launch?job=demo/app"))).isFalse();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/launch?cart=1&template=3"))).isFalse();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/launch?cart=false"))).isFalse();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/templates/new?from=cart&clone=2"))).isFalse();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/templates/new?batch=2"))).isFalse();
        assertThat(CartController.showsTheCart(LocalRedirects.page("/?folder=demo"))).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"/agent/access/add, /agent/access", "/agent/access, /agent/access",
            "/agent/operations/toggle, /agent/operations", "/agent/tokens/create, /agent/tokens",
            "/settings/jenkins/test, /settings/jenkins", "/settings/limits, /settings", "/settings, /settings",
            "/agent, /", "/agent/accessx, /", "/jobs/add, /", "/batches/3/stop, /", "/, /"})
    void theBackLinkIsTheLongestKnownScreen(String uri, String expected) {
        assertThat(UiExceptionHandler.backLink(new MockHttpServletRequest("POST", uri))).isEqualTo(expected);
    }

    @Test
    void tokenExpiryIsTheEndOfTheGivenUtcDay() {
        assertThat(TokensController.parseExpiry("2030-01-31")).isEqualTo(Instant.parse("2030-02-01T00:00:00Z"));
        assertThat(TokensController.parseExpiry("")).isNull();
        assertThatThrownBy(() -> TokensController.parseExpiry("31.01.2030")).isInstanceOf(GatewayException.class);
    }
}
