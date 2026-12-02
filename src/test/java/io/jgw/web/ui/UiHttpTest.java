package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.vault.CreatedAgentToken;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultStatus;
import io.jgw.web.api.RawHttp;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Real embedded Tomcat over raw sockets: what MockMvc cannot show - the session cookie attributes as Tomcat emits
 * them, the container error dispatch (HTML error pages for UI paths, JSON for the API), firewall rejections, and
 * the session id change on sign-in.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "gateway.data-dir=build/test-data/ui-http-${random.uuid}"})
class UiHttpTest {

    static final String PASSWORD = UiTestBase.PASSWORD;
    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
    private static final Pattern SESSION = Pattern.compile("JGW_SESSION=([^;]+)");

    @LocalServerPort
    int port;
    @Autowired
    VaultAdminService vault;
    @Autowired
    AdminSessions sessions;

    RawHttp http;

    @BeforeEach
    void setUp() throws Exception {
        http = new RawHttp(port);
        if (vault.status() == VaultStatus.UNINITIALIZED) {
            char[] code = Files.readString(vault.setupCodeFile(), StandardCharsets.US_ASCII).strip().toCharArray();
            vault.setup(code, PASSWORD.toCharArray(), true);
        } else if (vault.status() == VaultStatus.LOCKED) {
            vault.unlock(PASSWORD.toCharArray());
        }
    }

    record Browser(String cookie, String csrf) {
    }

    private static String sessionId(RawHttp.Response r) {
        String setCookie = r.header("Set-Cookie");
        if (setCookie == null) {
            return null;
        }
        Matcher m = SESSION.matcher(setCookie);
        return m.find() ? m.group(1) : null;
    }

    private static String csrf(RawHttp.Response r) {
        Matcher m = CSRF.matcher(r.body());
        assertThat(m.find()).as("CSRF field in " + r.body()).isTrue();
        return m.group(1);
    }

    private RawHttp.Response postForm(String path, String cookie, String... kv) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < kv.length; i += 2) {
            if (!body.isEmpty()) {
                body.append('&');
            }
            body.append(kv[i]).append('=').append(URLEncoder.encode(kv[i + 1], StandardCharsets.UTF_8));
        }
        return http.send("POST", path, body.toString().getBytes(StandardCharsets.UTF_8),
                "Content-Type: application/x-www-form-urlencoded", "Cookie: JGW_SESSION=" + cookie);
    }

    /** Signs in through the real pages; returns the post-login session cookie and a fresh CSRF token. */
    private Browser signIn() {
        RawHttp.Response unlockPage = http.get("/unlock");
        assertThat(unlockPage.status()).isEqualTo(200);
        String preCookie = sessionId(unlockPage);
        assertThat(preCookie).isNotNull();
        RawHttp.Response login = postForm("/unlock", preCookie, "_csrf", csrf(unlockPage), "masterPassword", PASSWORD);
        assertThat(login.status()).isEqualTo(302);
        String cookie = sessionId(login);
        assertThat(cookie).as("new session id after sign-in").isNotNull().isNotEqualTo(preCookie);
        // the pre-login session is gone
        assertThat(http.get("/agent/operations", "Cookie: JGW_SESSION=" + preCookie).status()).isEqualTo(302);
        RawHttp.Response home = http.get("/", "Cookie: JGW_SESSION=" + cookie);
        assertThat(home.status()).isEqualTo(200);
        return new Browser(cookie, csrf(home));
    }

    private static void assertSecurityHeaders(RawHttp.Response r, String what) {
        assertThat(r.header("Content-Security-Policy")).as(what).isEqualTo("default-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'");
        assertThat(r.header("Referrer-Policy")).as(what).isEqualTo("no-referrer");
        assertThat(r.header("Cache-Control")).as(what).isEqualTo("no-store");
        assertThat(r.header("X-Content-Type-Options")).as(what).isEqualTo("nosniff");
        assertThat(r.headers().keySet()).as(what).noneMatch(h -> h.startsWith("access-control-"));
    }

    @Test
    void sessionCookieIsHttpOnlyAndSameSiteStrict() {
        RawHttp.Response r = http.get("/unlock");
        String setCookie = r.header("Set-Cookie");
        assertThat(setCookie).startsWith("JGW_SESSION=").contains("HttpOnly").contains("SameSite=Strict")
                .doesNotContainIgnoringCase("Max-Age").doesNotContainIgnoringCase("Expires");
        assertSecurityHeaders(r, "/unlock");
    }

    @Test
    void signInChangesTheSessionIdAndLockEndsIt() {
        Browser b = signIn();
        RawHttp.Response jobs = http.get("/agent/access", "Cookie: JGW_SESSION=" + b.cookie());
        assertThat(jobs.status()).isEqualTo(200);
        assertSecurityHeaders(jobs, "/agent/access");
        // an admin session never authorizes the agent API
        RawHttp.Response api = http.get("/api/v1/help", "Cookie: JGW_SESSION=" + b.cookie());
        assertThat(api.status()).isEqualTo(401);
        assertThat(api.header("Set-Cookie")).isNull();

        RawHttp.Response lock = postForm("/lock", b.cookie(), "_csrf", b.csrf());
        assertThat(lock.status()).isEqualTo(302);
        assertThat(lock.header("Location")).endsWith("/unlock?locked");
        assertThat(vault.status()).isEqualTo(VaultStatus.LOCKED);
        RawHttp.Response after = http.get("/agent/access", "Cookie: JGW_SESSION=" + b.cookie());
        assertThat(after.status()).isEqualTo(302);
        assertThat(after.header("Location")).contains("/unlock");
        assertSecurityHeaders(after, "redirect");
    }

    @Test
    void bearerTokenOnUiPagesCreatesNoSession() {
        CreatedAgentToken token = vault.createAgentToken(PASSWORD.toCharArray(), vault.view().revision(),
                "http-" + System.nanoTime(), null, true);
        for (String path : List.of("/", "/agent/operations", "/agent/tokens", "/settings")) {
            RawHttp.Response r = http.get(path, http.auth(token.plaintext()));
            assertThat(r.status()).as(path).isEqualTo(302);
            assertThat(r.header("Location")).contains("/unlock");
            assertThat(r.header("Set-Cookie")).as(path).isNull();
        }
    }

    @Test
    void errorPagesForUiPathsAreGenericHtmlAndApiErrorsStayJson() {
        Browser b = signIn();
        RawHttp.Response notFound = http.get("/no-such-page", "Cookie: JGW_SESSION=" + b.cookie());
        assertThat(notFound.status()).isEqualTo(404);
        assertThat(notFound.header("Content-Type")).startsWith("text/html");
        assertThat(notFound.body()).contains("Not found").doesNotContain("no-such-page").doesNotContain("Exception")
                .doesNotContain("at io.jgw");
        assertSecurityHeaders(notFound, "404");
        UiTestBase.assertCspClean(notFound.body(), "404");

        for (String old : List.of("/jobs", "/operations", "/tokens", "/guide", "/jenkins")) {
            RawHttp.Response gone = http.get(old, "Cookie: JGW_SESSION=" + b.cookie());
            assertThat(gone.status()).as(old).isEqualTo(404);
            assertThat(gone.header("Location")).as(old).isNull();
            assertThat(gone.body()).as(old).contains("Not found");
            RawHttp.Response anonymous = http.get(old);
            assertThat(anonymous.status()).as(old).isEqualTo(302);
            assertThat(anonymous.header("Location")).as(old).endsWith("/unlock");
        }

        RawHttp.Response noCsrf = http.send("POST", "/agent/operations/disable-all", "revision=1".getBytes(StandardCharsets.UTF_8),
                "Content-Type: application/x-www-form-urlencoded", "Cookie: JGW_SESSION=" + b.cookie());
        assertThat(noCsrf.status()).isEqualTo(403);
        assertThat(noCsrf.header("Content-Type")).startsWith("text/html");
        assertThat(noCsrf.body()).contains("CSRF");
        assertSecurityHeaders(noCsrf, "403");

        RawHttp.Response wrongMethod = http.send("DELETE", "/unlock", null);
        assertThat(wrongMethod.status()).isIn(403, 405);
        assertSecurityHeaders(wrongMethod, "DELETE");

        RawHttp.Response firewall = http.get("/agent/access/..;/x");
        assertThat(firewall.status()).isEqualTo(400);
        assertThat(firewall.body()).doesNotContain("..;");
        assertSecurityHeaders(firewall, "firewall");

        RawHttp.Response apiNotFound = http.get("/api/v1/nope", http.auth("jgw_invalid"));
        assertThat(apiNotFound.header("Content-Type")).startsWith("application/json");
    }

    private static final Pattern ASSET_REF = Pattern.compile("<(?:link|script|img)\\b[^>]*?\\b(?:href|src)=\"([^\"]*)\"");
    private static final Pattern CSS_RULE = Pattern.compile("([^{}]+)\\{([^{}]*)}");
    private static final Pattern CSS_URL = Pattern.compile("url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)");
    private static final Pattern CLASS_ATTR = Pattern.compile("\\b(?:th:)?class(?:append)?=\"([^\"]*)\"");

    private static String templateSources() {
        StringBuilder sb = new StringBuilder();
        try {
            for (org.springframework.core.io.Resource r : new org.springframework.core.io.support
                    .PathMatchingResourcePatternResolver().getResources("classpath*:templates/**/*.html")) {
                sb.append(r.getContentAsString(StandardCharsets.UTF_8));
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        assertThat(sb.toString()).as("templates on the classpath").contains("is-invalid");
        return sb.toString();
    }
    private static final Pattern SELECTOR_CLASS = Pattern.compile("\\.([A-Za-z0-9_-]+)");

    private record CssRule(String selector, String body) {
        List<String> parts() {
            return java.util.Arrays.stream(selector.split(",")).map(s -> s.strip().replaceAll("\\s+", " ")).toList();
        }
    }

    private static List<CssRule> rules(String css) {
        String noComments = css.replaceAll("(?s)/\\*.*?\\*/", "");
        List<CssRule> out = new java.util.ArrayList<>();
        Matcher m = CSS_RULE.matcher(noComments);
        while (m.find()) {
            out.add(new CssRule(m.group(1).strip(), m.group(2)));
        }
        return out;
    }

    /**
     * Could this selector part match an element of our pages? All its classes must be used, and the attribute or
     * state conditions that our pages never produce (dark theme, radios, switches, validated forms, indeterminate
     * checkboxes) must be absent unless the pages do produce them.
     */
    private static boolean mayMatch(String part, java.util.Set<String> usedClasses, String allHtml) {
        Matcher c = SELECTOR_CLASS.matcher(part.replaceAll("\\[[^]]*]", ""));
        while (c.find()) {
            if (!usedClasses.contains(c.group(1))) {
                return false;
            }
        }
        if (part.contains("[data-bs-theme") && !allHtml.contains("data-bs-theme")) {
            return false;
        }
        if (part.contains("[type=radio]") && !allHtml.contains("type=\"radio\"")) {
            return false;
        }
        return !part.contains(":indeterminate") || allHtml.contains("indeterminate");
    }

    /**
     * Acceptance criterion 1 / AGENTS.md §2 invariant 11: every page loads only local assets that answer 200 with the security
     * headers; every url() of our stylesheet resolves; and no data: URL that the CSP ({@code default-src 'self'})
     * would block is effective for the elements our pages actually use - Bootstrap's data: SVGs for components we
     * use must be overridden in app.css by a rule with the identical selector (same specificity, loaded later).
     */
    @Test
    void pagesUseOnlyLocalAssetsAndNoCssUrlIsBlockedByTheCsp() {
        Browser b = signIn();
        StringBuilder html = new StringBuilder(http.get("/unlock").body());
        for (String page : UiTestBase.ADMIN_PAGES) {
            RawHttp.Response r = http.get(page, "Cookie: JGW_SESSION=" + b.cookie());
            assertSecurityHeaders(r, page);
            html.append(r.body());
        }
        String allHtml = html.toString();
        assertThat(allHtml).doesNotContain("data:").doesNotContain(" style=").doesNotContainPattern("<script(?![^>]*\\bsrc=)");
        java.util.Set<String> assets = new java.util.TreeSet<>();
        Matcher a = ASSET_REF.matcher(allHtml);
        while (a.find()) {
            String ref = a.group(1);
            assertThat(ref).as("only local assets").startsWith("/").doesNotStartWith("//");
            assets.add(ref);
        }
        assertThat(assets).contains("/css/app.css", "/js/app.js").anyMatch(x -> x.endsWith("/bootstrap.min.css"));
        java.util.Map<String, String> css = new java.util.LinkedHashMap<>();
        for (String asset : assets) {
            RawHttp.Response r = http.get(asset);
            assertThat(r.status()).as(asset).isEqualTo(200);
            assertSecurityHeaders(r, asset);
            if (asset.endsWith(".css")) {
                css.put(asset, r.body());
            }
        }

        // every url() of our own stylesheet is a local file that is served
        String appCss = css.get("/css/app.css");
        Matcher u = CSS_URL.matcher(appCss);
        int urls = 0;
        while (u.find()) {
            String ref = u.group(1).strip();
            assertThat(ref).as("app.css url()").startsWith("/").doesNotStartWith("//").doesNotStartWith("data:");
            RawHttp.Response r = http.get(ref);
            assertThat(r.status()).as(ref).isEqualTo(200);
            assertSecurityHeaders(r, ref);
            assertThat(r.header("Content-Type")).as(ref).startsWith("image/svg+xml");
            urls++;
        }
        assertThat(urls).as("check.svg and chevron.svg").isGreaterThanOrEqualTo(2);

        // data: URLs of Bootstrap that could take effect on our pages must be overridden in app.css
        // classes of the rendered pages plus every word in class/th:class/th:classappend of the templates (classes
        // that appear only conditionally, such as is-invalid after a failed form submission)
        java.util.Set<String> usedClasses = new java.util.HashSet<>();
        Matcher cl = CLASS_ATTR.matcher(allHtml + templateSources());
        while (cl.find()) {
            Matcher w = Pattern.compile("[A-Za-z][A-Za-z0-9_-]*").matcher(cl.group(1));
            while (w.find()) {
                usedClasses.add(w.group());
            }
        }
        List<CssRule> bootstrap = rules(css.entrySet().stream().filter(e -> e.getKey().endsWith("/bootstrap.min.css"))
                .findFirst().orElseThrow().getValue());
        List<CssRule> app = rules(appCss);
        List<String> blocked = new java.util.ArrayList<>();
        int checked = 0;
        for (CssRule rule : bootstrap) {
            for (String decl : rule.body().split(";")) {
                int colon = decl.indexOf(':');
                if (colon < 0 || !decl.contains("url(\"data:")) {
                    continue;
                }
                String prop = decl.substring(0, colon).strip();
                if (prop.startsWith("--")) {
                    // a custom property only matters where some active rule consumes it
                    boolean consumed = bootstrap.stream().anyMatch(r -> r.body().contains("var(" + prop)
                            && r.parts().stream().anyMatch(p -> mayMatch(p, usedClasses, allHtml)));
                    if (!consumed) {
                        continue;
                    }
                }
                for (String part : rule.parts()) {
                    if (!mayMatch(part, usedClasses, allHtml)) {
                        continue;
                    }
                    checked++;
                    boolean overridden = app.stream().anyMatch(r -> r.parts().contains(part)
                            && java.util.Arrays.stream(r.body().split(";")).anyMatch(d -> d.strip().startsWith(prop + ":")
                                    && !d.contains("data:")));
                    if (!overridden) {
                        blocked.add(part + " { " + prop + " }");
                    }
                }
            }
        }
        assertThat(checked).as("form-select, checkbox and is-invalid rules were examined").isGreaterThanOrEqualTo(4);
        assertThat(blocked).as("Bootstrap data: URLs that the CSP would block on our pages").isEmpty();
    }

    @Test
    void staticAssetsCarryTheSecurityHeaders() {
        for (String path : List.of("/webjars/bootstrap/dist/css/bootstrap.min.css", "/webjars/htmx.org/dist/htmx.min.js",
                "/css/app.css", "/js/app.js", "/img/favicon.svg")) {
            RawHttp.Response r = http.get(path);
            assertThat(r.status()).as(path).isEqualTo(200);
            assertSecurityHeaders(r, path);
            assertThat(r.header("Set-Cookie")).as(path).isNull();
        }
    }

    // ------------------------------------------------------------------ anonymous sessions (decision E13)

    @Test
    void cookielessPageViewsCannotGrowTheSessionStoreBeyondTheCap() {
        Browser admin = signIn();
        int cap = 20;
        sessions.maxAnonymous(cap);
        try {
            RawHttp.Response firstPage = http.get("/unlock");
            String first = sessionId(firstPage);
            String firstCsrf = csrf(firstPage);
            assertThat(first).isNotNull();
            for (int i = 0; i < 100; i++) {
                RawHttp.Response r = http.get(i % 2 == 0 ? "/unlock" : "/setup");
                assertThat(r.status()).isIn(200, 302);
                assertThat(sessions.anonymousCount()).as("after request " + (i + 1)).isLessThanOrEqualTo(cap);
            }
            assertThat(sessions.anonymousCount()).as("the listener tracks them").isEqualTo(cap);
            // the oldest anonymous session was evicted: its CSRF token no longer exists, a sign-in with it fails
            RawHttp.Response stale = postForm("/unlock", first, "_csrf", firstCsrf, "masterPassword", PASSWORD);
            assertThat(stale.status()).isEqualTo(403);
            // the flood ends neither the signed-in administrator's session ...
            assertThat(http.get("/agent/access", "Cookie: JGW_SESSION=" + admin.cookie()).status()).isEqualTo(200);
            // ... nor a new sign-in: the newest sign-in page always keeps its session
            Browser again = signIn();
            assertThat(http.get("/agent/access", "Cookie: JGW_SESSION=" + again.cookie()).status()).isEqualTo(200);
            assertThat(sessions.anonymousCount()).isLessThanOrEqualTo(cap);
        } finally {
            sessions.maxAnonymous(AdminSessions.DEFAULT_MAX_ANONYMOUS);
        }
    }

    @Test
    void signInWorksWhileAnotherProcessFloodsTheUnlockPage() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger flooded = new AtomicInteger();
        Thread flooder = Thread.ofPlatform().daemon().start(() -> {
            RawHttp other = new RawHttp(port);
            while (!stop.get()) {
                other.get("/unlock");
                flooded.incrementAndGet();
            }
        });
        try {
            while (flooded.get() < 50) {
                Thread.onSpinWait();
            }
            for (int i = 0; i < 3; i++) {
                Browser b = signIn();
                assertThat(http.get("/agent/operations", "Cookie: JGW_SESSION=" + b.cookie()).status()).isEqualTo(200);
            }
        } finally {
            stop.set(true);
            flooder.join(10_000);
        }
        assertThat(flooded.get()).isGreaterThan(50);
        assertThat(sessions.anonymousCount()).isLessThanOrEqualTo(AdminSessions.DEFAULT_MAX_ANONYMOUS);
    }

    // ------------------------------------------------------------------ hardening pins (decision F11)

    @Test
    void forwardedHeadersAreIgnored() {
        RawHttp.Response r = http.get("/agent/operations", "X-Forwarded-Host: evil.example", "X-Forwarded-Proto: https",
                "X-Forwarded-Port: 443", "X-Forwarded-Prefix: /evil", "Forwarded: host=evil.example;proto=https");
        assertThat(r.status()).isEqualTo(302);
        assertThat(r.header("Location")).contains("/unlock").doesNotContain("evil").doesNotStartWith("https:");
        // a forwarded client address does not turn a foreign Host into an allowed one either
        RawHttp.Response foreign = http.send("GET", "/unlock", null, "Host: evil.example:8090",
                "X-Forwarded-Host: 127.0.0.1:8090");
        assertThat(foreign.status()).isEqualTo(400);
    }

    @Test
    void thymeleafSecurityDialectIsNotOnTheClasspath() {
        assertThat(UiHttpTest.class.getClassLoader().getResource("org/thymeleaf/TemplateEngine.class")).isNotNull();
        assertThat(UiHttpTest.class.getClassLoader().getResource("org/thymeleaf/extras/springsecurity6/dialect/SpringSecurityDialect.class"))
                .isNull();
    }
}
