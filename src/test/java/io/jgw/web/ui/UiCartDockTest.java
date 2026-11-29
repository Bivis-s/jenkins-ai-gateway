package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.batch.BatchStore;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import io.jgw.jenkins.FakeJenkins;
import io.jgw.vault.JenkinsConnectionUpdate;
import java.net.URI;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.servlet.ModelAndView;

/**
 * The cart dock keeps the page. Without JavaScript every cart form answers 303 to the page it
 * came from ({@code back}, only a known local page, otherwise {@code /}) with the dock open; with htmx the answer is
 * the open dock alone, swapped in place, except on the screens that show the cart themselves (launch form of the cart,
 * template editor from the cart: {@code HX-Redirect}) and on the home screen when the cart becomes full or stops
 * being full ({@code HX-Refresh}). {@code back} can never leave the UI (open redirect).
 */
class UiCartDockTest extends UiTestBase {

    private static final String APP = "dock/app";
    private static final String LIB = "dock/lib";
    private static final String FOLDER_PAGE = "/?folder=dock";
    private static final Pattern BACK = Pattern.compile("name=\"back\" value=\"([^\"]*)\"");
    /** The empty, hidden dock placeholder that htmx fills. */
    private static final String HIDDEN_DOCK = "<div id=\"cart-dock\" class=\"cart-dock\"[^>]* hidden=\"hidden\">\\s*</div>";

    @Autowired
    BatchStore store;
    @Autowired
    UiExceptionHandler exceptionHandler;

    private FakeJenkins jenkins;
    private MockHttpSession admin;

    @BeforeEach
    void setUp() throws Exception {
        String job = """
                {"_class":"hudson.model.FreeStyleProject","name":"%s","fullName":"dock/%s","buildable":true,"property":[]}""";
        jenkins = FakeJenkins.http().json("/whoAmI/api/json", "{\"name\":\"gateway-test\",\"authenticated\":true}")
                .json("/api/json", """
                        {"_class":"hudson.model.Hudson","jobs":[
                         {"_class":"com.cloudbees.hudson.plugins.folder.Folder","name":"dock","fullName":"dock","jobs":[
                           {"_class":"hudson.model.FreeStyleProject","name":"app","fullName":"dock/app"},
                           {"_class":"hudson.model.FreeStyleProject","name":"lib","fullName":"dock/lib"}]}]}""")
                .json("/job/dock/api/json", """
                        {"_class":"com.cloudbees.hudson.plugins.folder.Folder","fullName":"dock","jobs":[
                         {"_class":"hudson.model.FreeStyleProject","name":"app","fullName":"dock/app","color":"blue",
                          "buildable":true},
                         {"_class":"hudson.model.FreeStyleProject","name":"lib","fullName":"dock/lib","color":"blue",
                          "buildable":true}]}""")
                .json("/job/dock/job/app/api/json", job.formatted("app", "app"))
                .json("/job/dock/job/lib/api/json", job.formatted("lib", "lib"));
        admin = adminSession();
        connect(jenkins.baseUrl() + "/");
        setMaxRuns(Limits.DEFAULT_MAX_BATCH_RUNS);
        store.clearCart();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            ensureUnlocked();
            setMaxRuns(Limits.DEFAULT_MAX_BATCH_RUNS);
            connect(fakeJenkinsUrl());
            store.clearCart();
        } finally {
            jenkins.close();
        }
    }

    private void connect(String url) {
        vault.updateJenkinsConnection(PASSWORD.toCharArray(), revision(),
                new JenkinsConnectionUpdate(url, "gateway-test", JENKINS_TOKEN.toCharArray(), null, true));
    }

    private void setMaxRuns(int maxRuns) {
        Limits l = view().limits();
        if (l.maxBatchRuns() == maxRuns) {
            return;
        }
        Limits changed = new Limits(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), l.triggersPerHour(),
                l.stopsPerHour(), l.maxConcurrentOperations(), l.maxConcurrentDownloads(), l.logChunkBytes(),
                l.logScanBytes(), l.artifactMaxBytes(), l.artifactDownloadTimeoutSeconds(), l.pageSize(), maxRuns,
                l.draftsPerToken(), l.archiveMaxBytes(), l.archiveDownloadTimeoutSeconds());
        vault.updateLimits(PASSWORD.toCharArray(), revision(), changed, view().settings().launchConfirmWindowMinutes());
    }

    private static String flat(String html) {
        return html.replaceAll("\\s+", " ");
    }

    private void fill(String... jobs) {
        store.clearCart();
        for (String j : jobs) {
            store.addToCart(JobName.parse(j), 50);
        }
    }

    private List<String> cart() {
        return store.cart().stream().map(JobName::fullName).toList();
    }

    /** The {@code back} value every dock form of a page carries (all the same). */
    private static String back(String html) {
        Matcher m = BACK.matcher(html);
        assertThat(m.find()).as("a dock form with back").isTrue();
        String value = m.group(1);
        while (m.find()) {
            assertThat(m.group(1)).isEqualTo(value);
        }
        return value.replace("&amp;", "&");
    }

    private MvcResult send(MockHttpServletRequestBuilder request, boolean htmx) throws Exception {
        if (htmx) {
            request.header("HX-Request", "true");
        }
        return mvc.perform(request.session(admin).with(csrf())).andReturn();
    }

    /** A dock form (+1, ×, Clear) posted from {@code back}. */
    private MvcResult dock(String route, String back, int position, boolean htmx) throws Exception {
        MockHttpServletRequestBuilder b = post(route).param("back", back);
        if (position > 0) {
            b.param("position", Integer.toString(position));
        }
        return send(b, htmx);
    }

    /** Without JavaScript: 303 to {@code expected} with the dock open on that page. */
    private String assertRedirectWithOpenDock(MvcResult r, String expected) throws Exception {
        assertThat(r.getResponse().getStatus()).isEqualTo(303);
        assertThat(r.getResponse().getHeader("Location")).isEqualTo(expected);
        assertThat(r.getFlashMap().get("cartOpen")).isEqualTo(true);
        // like a browser: the flash attribute travels in the session, bound to the redirect target
        MvcResult page = mvc.perform(MockMvcRequestBuilders.get(URI.create(expected)).header("Host", HOST).session(admin))
                .andReturn();
        assertThat(page.getResponse().getStatus()).as(expected).isEqualTo(200);
        String html = body(page);
        assertCspClean(html, expected);
        return html;
    }

    /** With htmx: the dock alone, open, with this count; no navigation. */
    private String assertDockInPlace(MvcResult r, int count) throws Exception {
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        assertThat(r.getResponse().getHeader("HX-Redirect")).isNull();
        assertThat(r.getResponse().getHeader("HX-Refresh")).isNull();
        assertThat(r.getResponse().getHeader("Location")).isNull();
        String html = body(r).strip();
        assertCspClean(html, "dock");
        assertThat(html).doesNotContain("<html").doesNotContain("<main").startsWith("<div id=\"cart-dock\"");
        assertThat(flat(html)).contains("hx-target=\"#cart-dock\" hx-swap=\"outerHTML\"");
        if (count == 0) {
            assertThat(html).contains("hidden=\"hidden\"").doesNotContain("<details");
        } else {
            assertThat(html).contains("<details open=\"open\">").contains("Batch (" + count + ")")
                    .doesNotContain("hidden=\"hidden\"");
        }
        return html;
    }

    // ------------------------------------------------------------------ job browser with a folder

    @Test
    void addToBatchFromAFolderStaysThereWithTheDockOpen() throws Exception {
        String folder = flat(page(admin, FOLDER_PAGE));
        assertCspClean(folder, FOLDER_PAGE);
        assertThat(folder).contains("hx-post=\"/cart/add\" hx-target=\"#cart-dock\"")
                .contains("name=\"folder\" value=\"dock\"").containsPattern(HIDDEN_DOCK);

        MvcResult plain = send(post("/cart/add").param("job", APP).param("folder", "dock"), false);
        String html = assertRedirectWithOpenDock(plain, FOLDER_PAGE);
        assertThat((String) plain.getFlashMap().get("notice")).isEqualTo("Added dock/app to the batch (1).");
        assertThat(flat(html)).contains("<details open=\"open\">").contains("Batch (1)").contains("id=\"job-table\"");
        assertThat(back(html)).isEqualTo(FOLDER_PAGE);
        // without the flash attribute (a normal page load) the dock is closed
        assertThat(page(admin, FOLDER_PAGE)).contains("<details>").doesNotContain("<details open");

        MvcResult htmx = send(post("/cart/add").param("job", LIB).param("folder", "dock"), true);
        String dock = assertDockInPlace(htmx, 2);
        assertThat(dock).contains("id=\"cart-notice\"").contains("Added dock/lib to the batch (2).");
        assertThat(back(dock)).isEqualTo(FOLDER_PAGE);
        assertThat(cart()).containsExactly(APP, LIB);

        // search and agent view are kept too, re-encoded
        MvcResult search = send(post("/cart/add").param("job", APP).param("q", "dock/app").param("asAgent", "true"), false);
        assertRedirectWithOpenDock(search, "/?asAgent=true&q=dock%2Fapp");

        // a refused add: the warning in the dock, which is shown even when the cart is empty
        store.clearCart();
        MvcResult refused = send(post("/cart/add").param("job", "dock/none").param("folder", "dock"), true);
        String warned = body(refused);
        assertThat(warned).contains("<details open=\"open\">").contains("Batch (0)").contains("id=\"cart-warning\"")
                .contains("Not added:").doesNotContain("hidden=\"hidden\"");
        assertCspClean(warned, "refused add");
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void everyDockFormOnAFolderPageStaysOnThatPage() throws Exception {
        fill(APP, LIB);
        String page = page(admin, FOLDER_PAGE);
        assertThat(back(page)).isEqualTo(FOLDER_PAGE);
        assertThat(page).contains("hx-post=\"/cart/duplicate\"").contains("hx-post=\"/cart/remove\"")
                .contains("hx-post=\"/cart/clear\"").contains("data-confirm=\"Remove every job from the batch?\"");

        // +1, without and with htmx
        assertRedirectWithOpenDock(dock("/cart/duplicate", FOLDER_PAGE, 1, false), FOLDER_PAGE);
        assertThat(cart()).containsExactly(APP, APP, LIB);
        assertDockInPlace(dock("/cart/duplicate", FOLDER_PAGE, 3, true), 4);
        assertThat(cart()).containsExactly(APP, APP, LIB, LIB);

        // ×, without and with htmx
        assertThat(flat(assertRedirectWithOpenDock(dock("/cart/remove", FOLDER_PAGE, 1, false), FOLDER_PAGE)))
                .contains("Batch (3)");
        assertDockInPlace(dock("/cart/remove", FOLDER_PAGE, 1, true), 2);
        assertThat(cart()).containsExactly(LIB, LIB);
        // a stale position: nothing changes, the warning is shown in the open dock
        assertThat(assertDockInPlace(dock("/cart/remove", FOLDER_PAGE, 9, true), 2))
                .contains("That entry is no longer in the batch.");

        // removing the last job hides the dock
        assertDockInPlace(dock("/cart/remove", FOLDER_PAGE, 1, true), 1);
        assertDockInPlace(dock("/cart/remove", FOLDER_PAGE, 1, true), 0);
        assertThat(cart()).isEmpty();
        fill(APP);
        String gone = assertRedirectWithOpenDock(dock("/cart/remove", FOLDER_PAGE, 1, false), FOLDER_PAGE);
        assertThat(gone).containsPattern(HIDDEN_DOCK).doesNotContain("<details open");

        // Clear, without and with htmx: stays on the page, the dock is hidden
        fill(APP, LIB);
        MvcResult cleared = dock("/cart/clear", FOLDER_PAGE, 0, false);
        assertRedirectWithOpenDock(cleared, FOLDER_PAGE);
        assertThat((String) cleared.getFlashMap().get("notice")).isEqualTo("The batch was cleared.");
        assertThat(cart()).isEmpty();
        fill(APP, LIB);
        assertDockInPlace(dock("/cart/clear", FOLDER_PAGE, 0, true), 0);
        assertThat(cart()).isEmpty();
    }

    // ------------------------------------------------------------------ other pages

    @Test
    void dockFormsOnTheBatchesScreenStayThere() throws Exception {
        fill(APP);
        String batches = page(admin, "/batches");
        assertCspClean(batches, "/batches");
        assertThat(back(batches)).isEqualTo("/batches");
        assertRedirectWithOpenDock(dock("/cart/duplicate", "/batches", 1, false), "/batches");
        assertDockInPlace(dock("/cart/duplicate", "/batches", 1, true), 3);
        assertDockInPlace(dock("/cart/remove", "/batches", 1, true), 2);
        assertRedirectWithOpenDock(dock("/cart/remove", "/batches", 1, false), "/batches");
        assertRedirectWithOpenDock(dock("/cart/clear", "/batches", 0, false), "/batches");
        fill(APP);
        assertDockInPlace(dock("/cart/clear", "/batches", 0, true), 0);
        assertThat(cart()).isEmpty();
    }

    @Test
    void aChangeOnTheLaunchFormOfTheCartLoadsThatFormAgain() throws Exception {
        fill(APP, LIB);
        for (String launch : List.of("/launch?cart=1", "/launch?cart=true")) {
            String form = page(admin, launch);
            assertCspClean(form, launch);
            assertThat(back(form)).isEqualTo("/launch?cart=1");
        }
        String launch = "/launch?cart=1";

        // without JavaScript: back to the form, which now shows the new cart, with the dock open
        String after = flat(assertRedirectWithOpenDock(dock("/cart/duplicate", launch, 1, false), launch));
        assertThat(after).contains("Batch (3)").contains("<details open=\"open\">");
        assertThat(Pattern.compile("name=\"run\" value=\"dock/").matcher(after).results().count()).isEqualTo(3);

        // with htmx: a full load of the form (HX-Redirect), with the dock open there
        for (String route : List.of("/cart/duplicate", "/cart/remove")) {
            MvcResult r = dock(route, launch, 1, true);
            assertThat(r.getResponse().getStatus()).as(route).isEqualTo(200);
            assertThat(r.getResponse().getHeader("HX-Redirect")).as(route).isEqualTo(launch);
            String reloaded = flat(page(admin, launch));
            assertThat(reloaded).as(route).contains("<details open=\"open\">");
            assertThat(page(admin, launch)).as("the flash attribute is used once").doesNotContain("<details open");
        }
        assertThat(cart()).containsExactly(APP, APP, LIB);
        MvcResult cleared = dock("/cart/clear", launch, 0, true);
        assertThat(cleared.getResponse().getHeader("HX-Redirect")).isEqualTo(launch);
        assertThat(cart()).isEmpty();
        assertThat(page(admin, launch)).contains("The batch is empty.");

        // a launch form of one job does not show the cart: the dock is updated in place
        fill(APP);
        String single = "/launch?job=dock%2Flib";
        assertThat(back(page(admin, "/launch?job=dock/lib"))).isEqualTo(single);
        assertDockInPlace(dock("/cart/duplicate", single, 1, true), 2);
        assertThat(jenkins.requests("POST")).isEmpty();
    }

    @Test
    void aChangeInTheTemplateEditorOpenedFromTheCartLoadsTheEditorAgain() throws Exception {
        fill(APP);
        String editor = "/templates/new?from=cart";
        assertThat(back(page(admin, editor))).isEqualTo(editor);
        MvcResult r = dock("/cart/duplicate", editor, 1, true);
        assertThat(r.getResponse().getHeader("HX-Redirect")).isEqualTo(editor);
        assertThat(flat(page(admin, editor))).contains("name=\"cartJob\" value=\"dock/app\"")
                .contains("<details open=\"open\">").contains("Batch (2)");
        assertRedirectWithOpenDock(dock("/cart/remove", editor, 1, false), editor);
        // the editor of a template from a batch or a clone does not show the cart
        assertDockInPlace(dock("/cart/duplicate", "/templates/new?batch=1", 1, true), 2);
    }

    @Test
    void theJobsScreenIsReloadedWhenTheCartBecomesFullOrStopsBeingFull() throws Exception {
        setMaxRuns(2);
        fill(APP);
        // not full -> full: the Add to batch buttons change, so the page is reloaded with the dock open
        MvcResult full = send(post("/cart/add").param("job", LIB).param("folder", "dock"), true);
        assertThat(full.getResponse().getHeader("HX-Refresh")).isEqualTo("true");
        String reloaded = flat(page(admin, FOLDER_PAGE));
        assertThat(reloaded).contains("<details open=\"open\">").contains("Batch (2)")
                .contains("Added dock/lib to the batch (2).")
                .contains("cart-add\" disabled=\"disabled\">Add to batch</button>").doesNotContain("cart-add\">Add to batch")
                .contains("A batch can have at most <span>2</span> runs (<a href=\"/settings#limit-maxBatchRuns\">Settings</a>).");
        // the tooltip of a disabled Add to batch button cannot hold a link: it names the setting and its page
        assertThat(reloaded).contains("title=\"A batch can have at most 2 runs (Runs in one batch on Settings → "
                + "Limits and password).\"").doesNotContain("runs (Settings).\"");
        assertCspClean(reloaded, "full");
        // the linked field exists on the settings screen
        assertThat(page(admin, "/settings")).contains("id=\"limit-maxBatchRuns\"");

        // full -> not full: reloaded again
        MvcResult freed = dock("/cart/remove", FOLDER_PAGE, 2, true);
        assertThat(freed.getResponse().getHeader("HX-Refresh")).isEqualTo("true");
        assertThat(flat(page(admin, FOLDER_PAGE))).contains("<details open=\"open\">")
                .contains("cart-add\">Add to batch").doesNotContain("cart-add\" disabled");
        // no change of "full": in place
        assertDockInPlace(dock("/cart/remove", FOLDER_PAGE, 1, true), 0);
        // on a screen without Add to batch buttons a change of "full" does not reload
        fill(APP);
        assertDockInPlace(dock("/cart/duplicate", "/batches", 1, true), 2);
        // +1 is disabled in a full cart and refused when posted anyway
        assertThat(assertDockInPlace(dock("/cart/duplicate", "/batches", 1, true), 2)).contains("Not added:")
                .contains("at most 2 runs");
    }

    // ------------------------------------------------------------------ back: open redirect

    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example", "//evil.example", "/\\evil.example", "/%2F%2Fevil.example",
            "/%2f%2Fevil.example", "/%5Cevil.example", "%2F%2Fevil.example", "/\\/evil.example", "\\\\evil.example",
            "http:evil.example", "/./evil.example", "/no/such/page", "/cart/clear", "/?q=a\r\nLocation: https://evil.example",
            "/\r\nLocation: https://evil.example", "/?q=%0d%0aSet-Cookie:%20x=1", "/batches?x=//evil.example",
            " https://evil.example", "launch", ""})
    void aBackOutsideTheUiReturnsToTheHomeScreen(String back) throws Exception {
        fill(APP);
        MvcResult plain = dock("/cart/duplicate", back, 1, false);
        assertThat(plain.getResponse().getStatus()).isEqualTo(303);
        assertThat(plain.getResponse().getHeader("Location")).isEqualTo("/");
        MvcResult htmx = dock("/cart/duplicate", back, 1, true);
        assertThat(htmx.getResponse().getHeader("HX-Redirect")).isNull();
        assertThat(htmx.getResponse().getHeaderNames()).allSatisfy(h -> assertThat(
                String.join(",", htmx.getResponse().getHeaders(h))).doesNotContain("evil"));
        assertThat(back(body(htmx))).isEqualTo("/");
        assertThat(body(htmx)).doesNotContain("evil");
        MvcResult cleared = dock("/cart/clear", back, 0, false);
        assertThat(cleared.getResponse().getHeader("Location")).isEqualTo("/");
    }

    @Test
    void anOverLongBackReturnsToTheHomeScreen() throws Exception {
        fill(APP);
        String longBack = "/batches?q=" + "a".repeat(LocalRedirects.MAX_PAGE_LENGTH);
        assertThat(dock("/cart/remove", longBack, 1, false).getResponse().getHeader("Location")).isEqualTo("/");
        assertThat(cart()).isEmpty();
    }

    @Test
    void theCurrentPageComesFromTheRequestAndIsValidatedToo() throws Exception {
        fill(APP);
        // a query that is not safe as a target: the forms return to the home screen
        assertThat(back(page(admin, "/?folder=dock&q=//evil.example"))).isEqualTo("/");
        // a Referer is never used
        MvcResult r = mvc.perform(get("/batches").session(admin).header("Referer", "https://evil.example/")).andReturn();
        assertThat(back(body(r))).isEqualTo("/batches");
        MvcResult posted = mvc.perform(post("/cart/duplicate").session(admin).with(csrf()).param("position", "1")
                .header("Referer", "https://evil.example/")).andReturn();
        assertThat(posted.getResponse().getHeader("Location")).isEqualTo("/");
        // special characters of a query value are re-encoded
        MvcResult special = mvc.perform(MockMvcRequestBuilders.get(URI.create("/?folder=dock&q=%3Cb%3E%22x%22+y"))
                .header("Host", HOST).session(admin)).andReturn();
        assertThat(back(body(special))).isEqualTo("/?folder=dock&q=%3Cb%3E%22x%22%20y");
    }

    // ------------------------------------------------------------------ CSRF, session

    @Test
    void everyCartPostStillNeedsTheCsrfTokenAlsoWithHtmx() throws Exception {
        fill(APP);
        for (String route : List.of("/cart/add", "/cart/remove", "/cart/duplicate", "/cart/clear")) {
            for (boolean htmx : List.of(false, true)) {
                MockHttpServletRequestBuilder b = post(route).session(admin).param("job", LIB).param("position", "1")
                        .param("back", FOLDER_PAGE);
                if (htmx) {
                    b.header("HX-Request", "true");
                }
                assertThat(mvc.perform(b).andReturn().getResponse().getStatus()).as(route).isEqualTo(403);
                MockHttpServletRequestBuilder invalid = post(route).session(admin).with(csrf().useInvalidToken())
                        .param("job", LIB).param("position", "1").param("back", FOLDER_PAGE);
                if (htmx) {
                    invalid.header("HX-Request", "true");
                }
                assertThat(mvc.perform(invalid).andReturn().getResponse().getStatus()).as(route).isEqualTo(403);
            }
        }
        assertThat(cart()).containsExactly(APP);
    }

    @Test
    void anHtmxCartRequestWithoutASessionIsSentToTheUnlockPageAsAWhole() throws Exception {
        fill(APP);
        MvcResult r = mvc.perform(post("/cart/duplicate").with(csrf()).header("HX-Request", "true")
                .param("position", "1").param("back", FOLDER_PAGE)).andReturn();
        assertThat(r.getResponse().getStatus()).isIn(401, 403);
        assertThat(cart()).containsExactly(APP);
        // a vault locked while the request runs: HX-Redirect instead of a redirect htmx would follow into the dock
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/cart/duplicate");
        request.addHeader("HX-Request", "true");
        MockHttpServletResponse response = new MockHttpServletResponse();
        ModelAndView mav = exceptionHandler.gateway(new GatewayException(ErrorCode.VAULT_LOCKED, "locked", null, null),
                request, response);
        assertThat(mav.isEmpty()).isTrue();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("HX-Redirect")).isEqualTo("/unlock");
        MockHttpServletRequest plain = new MockHttpServletRequest("POST", "/cart/duplicate");
        ModelAndView redirect = exceptionHandler.gateway(new GatewayException(ErrorCode.VAULT_LOCKED, "locked", null,
                null), plain, new MockHttpServletResponse());
        assertThat(redirect.getViewName()).isEqualTo("redirect:/unlock");
    }
}
