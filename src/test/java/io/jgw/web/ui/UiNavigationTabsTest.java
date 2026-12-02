package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.vault.VaultView;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Navigation of the Agent and Settings screens: every full page of a section shows the section's tabs with exactly one
 * active tab, HTMX fragments show none, the navbar menu highlights the current page, and the tabs and the navbar menu
 * have the same links, labels and order (two fragments in fragments/layout.html, kept in step by this test).
 */
class UiNavigationTabsTest extends UiTestBase {

    private static final Pattern LINK = Pattern.compile("<a\\b([^>]*)>([^<]*)</a>");
    private static final Pattern HREF = Pattern.compile("\\bhref=\"([^\"]*)\"");
    private static final Pattern CLASS = Pattern.compile("\\bclass=\"([^\"]*)\"");

    /** One link of a menu or a tab row. */
    record Item(String href, String label, boolean active) {
        Item withoutState() {
            return new Item(href, label, false);
        }
    }

    private MockHttpSession admin;

    @BeforeEach
    void signIn() throws Exception {
        ensureFixtures();
        admin = adminSession();
    }

    // ------------------------------------------------------------------ parsing

    private static String block(String html, String start, String end) {
        int from = html.indexOf(start);
        assertThat(from).as("missing " + start).isNotNegative();
        int to = html.indexOf(end, from);
        assertThat(to).as("unterminated " + start).isPositive();
        return html.substring(from, to);
    }

    private static List<Item> items(String block) {
        List<Item> items = new ArrayList<>();
        Matcher m = LINK.matcher(block);
        while (m.find()) {
            Matcher href = HREF.matcher(m.group(1));
            assertThat(href.find()).as(m.group()).isTrue();
            Matcher cls = CLASS.matcher(m.group(1));
            boolean active = cls.find() && List.of(cls.group(1).split("\\s+")).contains("active");
            // the active item is also announced to assistive technology, and only the active one
            assertThat(m.group(1).contains("aria-current=\"page\"")).as("aria-current of " + m.group())
                    .isEqualTo(active);
            items.add(new Item(href.group(1), m.group(2).strip(), active));
        }
        return items;
    }

    private static List<Item> menu(String html, String id) {
        return items(block(html, "<details class=\"menu nav-menu\" id=\"" + id + "\">", "</details>"));
    }

    private static String menuSummary(String html, String id) {
        return block(html, "<details class=\"menu nav-menu\" id=\"" + id + "\">", "</summary>");
    }

    private static List<Item> tabs(String html, String id) {
        assertThat(html.split("nav nav-tabs", -1)).as("exactly one row of tabs").hasSize(2);
        return items(block(html, "<ul class=\"nav nav-tabs mb-3\" id=\"" + id + "\">", "</ul>"));
    }

    private static List<String> active(List<Item> items) {
        return items.stream().filter(Item::active).map(Item::href).toList();
    }

    /** The page shows the Agent tabs with exactly {@code tab} active, and the navbar menu highlights the same page. */
    private static void assertAgentPage(String html, String tab, String what) {
        assertThat(active(tabs(html, "agent-tabs"))).as(what).containsExactly(tab);
        assertThat(html).as(what).doesNotContain("id=\"settings-tabs\"");
        assertThat(active(menu(html, "nav-agent"))).as(what).containsExactly(tab);
        assertThat(active(menu(html, "nav-settings"))).as(what).isEmpty();
        assertThat(menuSummary(html, "nav-agent")).as(what).contains("class=\"nav-link active\"");
        assertThat(menuSummary(html, "nav-settings")).as(what).doesNotContain("active");
        // one section heading, then the tabs, then the page
        assertThat(html).as(what).contains("<h1 class=\"h3 mb-3\">Agent</h1>");
        assertThat(html.indexOf("<h1")).as(what).isLessThan(html.indexOf("id=\"agent-tabs\""));
        assertThat(html.split("<h1", -1)).as(what).hasSize(2);
    }

    private String render(MockHttpServletRequestBuilder request, int status) throws Exception {
        MvcResult r = mvc.perform(request.session(admin)).andReturn();
        String html = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getResponse().getStatus()).as(html).isEqualTo(status);
        return html;
    }

    // ------------------------------------------------------------------ consistency of menu and tabs

    @Test
    void theAgentTabsHaveTheLinksLabelsAndOrderOfTheAgentMenu() throws Exception {
        String html = page(admin, "/agent/guide");
        List<Item> menu = menu(html, "nav-agent").stream().map(Item::withoutState).toList();
        List<Item> tabs = tabs(html, "agent-tabs").stream().map(Item::withoutState).toList();
        assertThat(menu).isNotEmpty();
        assertThat(tabs).isEqualTo(menu);
        assertThat(menu).extracting(Item::href).allMatch(h -> h.startsWith("/agent/"));
    }

    @Test
    void theSettingsTabsHaveTheLinksLabelsAndOrderOfTheSettingsMenu() throws Exception {
        String html = page(admin, "/settings");
        List<Item> menu = menu(html, "nav-settings").stream().map(Item::withoutState).toList();
        List<Item> tabs = tabs(html, "settings-tabs").stream().map(Item::withoutState).toList();
        assertThat(menu).isNotEmpty();
        assertThat(tabs).isEqualTo(menu);
        assertThat(menu).extracting(Item::href).allMatch(h -> h.startsWith("/settings"));
    }

    // ------------------------------------------------------------------ Agent pages

    @ParameterizedTest
    @CsvSource({
            "/agent/operations, /agent/operations",
            "/agent/access, /agent/access",
            "/agent/access?coverage=true, /agent/access",
            "/agent/access/edit?pattern=fixture/**, /agent/access",
            "/agent/access/grant?job=other/app&need=trigger, /agent/access",
            "/agent/tokens, /agent/tokens",
            "/agent/guide, /agent/guide"})
    void everyAgentPageShowsTheTabsWithItsSectionActive(String path, String tab) throws Exception {
        assertAgentPage(page(admin, path), tab, path);
    }

    @Test
    void subPagesKeepTheirOwnHeadingBelowTheTabs() throws Exception {
        String edit = page(admin, "/agent/access/edit?pattern=" + FIXTURE_RULE);
        assertThat(edit).containsPattern("<h2 class=\"h4 mb-3\">Edit rule <span class=\"mono\">fixture/\\*\\*</span></h2>");
        assertThat(edit.indexOf("id=\"agent-tabs\"")).isLessThan(edit.indexOf("Edit rule <span"));
        String grant = page(admin, "/agent/access/grant?job=other/app&need=trigger");
        assertThat(grant).contains("<h2 class=\"h4 mb-3\">Grant access</h2>");
        assertThat(grant.indexOf("id=\"agent-tabs\"")).isLessThan(grant.indexOf(">Grant access</h2>"));
    }

    @Test
    void theGrantErrorPageAlsoShowsTheTabs() throws Exception {
        String html = render(get("/agent/access/grant"), 400);
        assertThat(html).contains("id=\"grant-error\"");
        assertAgentPage(html, "/agent/access", "grant error");
    }

    /** One policy form sent with a wrong master password: the page is rendered again with the error. */
    private record Case(String what, MockHttpServletRequestBuilder request, String tab) {
    }

    // At most five wrong passwords per test: the re-entry limiter allows ten per minute and is reset before each test.
    private void assertReRenderedWithTabs(List<Case> cases) throws Exception {
        VaultView before = view();
        for (Case c : cases) {
            MvcResult r = mvc.perform(c.request().session(admin).with(csrf()).param("revision", Long.toString(revision()))
                    .param("masterPassword", "wrong password")).andReturn();
            String html = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(r.getResponse().getStatus()).as(c.what()).isBetween(400, 499);
            assertThat(html).as(c.what()).contains("is-invalid");
            assertAgentPage(html, c.tab(), c.what());
        }
        assertThat(view()).isEqualTo(before);
    }

    @Test
    void formErrorReRendersOfOperationsShowTheTabs() throws Exception {
        assertReRenderedWithTabs(List.of(
                new Case("operations toggle", post("/agent/operations/toggle").param("operationId", "builds.stop")
                        .param("enabled", "true"), "/agent/operations"),
                new Case("operations bulk", post("/agent/operations/bulk").param("operationIds", "jobs.list")
                        .param("group", "READ").param("enabled", "true"), "/agent/operations"),
                new Case("operations disable-all", post("/agent/operations/disable-all"), "/agent/operations")));
    }

    @Test
    void formErrorReRendersOfJobAccessShowTheTabs() throws Exception {
        assertReRenderedWithTabs(List.of(
                new Case("access add", post("/agent/access/add").param("pattern", "other/**").param("read", "true"),
                        "/agent/access"),
                new Case("access update", post("/agent/access/update").param("existingPattern", FIXTURE_RULE)
                        .param("pattern", FIXTURE_RULE).param("read", "true"), "/agent/access"),
                new Case("access delete", post("/agent/access/delete").param("pattern", FIXTURE_RULE), "/agent/access"),
                new Case("access grant", post("/agent/access/grant").param("job", "other/app").param("need", "trigger")
                        .param("option", "exact").param("key", "x"), "/agent/access")));
    }

    @Test
    void formErrorReRendersOfTokensShowTheTabs() throws Exception {
        String tokenId = view().agentTokens().stream().filter(t -> t.name().equals(FIXTURE_TOKEN)).findFirst()
                .orElseThrow().id();
        assertReRenderedWithTabs(List.of(
                new Case("tokens create", post("/agent/tokens/create").param("name", "tabs-wrong")
                        .param("dockerConfirmed", "true"), "/agent/tokens"),
                new Case("tokens revoke", post("/agent/tokens/revoke").param("tokenId", tokenId), "/agent/tokens")));
    }

    @Test
    void theTokenCreatedPageShowsTheTabsWithTokensActive() throws Exception {
        String name = "tabs-" + System.nanoTime();
        String html = render(post("/agent/tokens/create").with(csrf()).param("name", name)
                .param("dockerConfirmed", "true").param("revision", Long.toString(revision()))
                .param("masterPassword", PASSWORD), 200);
        try {
            assertAgentPage(html, "/agent/tokens", "token created");
            assertThat(html).contains("<h2 class=\"h4 mb-3\">Token <span>" + name + "</span> created</h2>")
                    .contains("This is the only time the token is shown.");
            assertThat(html.indexOf("id=\"agent-tabs\"")).isLessThan(html.indexOf("This is the only time"));
        } finally {
            String id = view().agentTokens().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow().id();
            vault.revokeAgentToken(PASSWORD.toCharArray(), revision(), id);
        }
    }

    @Test
    void htmxFragmentsHaveNoTabs() throws Exception {
        String coverage = page(admin, "/agent/access/coverage");
        assertThat(coverage).contains("id=\"rule-coverage\"").doesNotContain("nav-tabs").doesNotContain("<nav")
                .doesNotContain("<h1");
    }

    // ------------------------------------------------------------------ Settings pages

    @ParameterizedTest
    @CsvSource({
            "/settings/jenkins, /settings/jenkins",
            "/settings, /settings",
            "/settings/batches, /settings/batches",
            "/settings/journal, /settings/journal",
            "/settings/display, /settings/display"})
    void theSettingsMenuAndTabsHighlightTheCurrentPage(String path, String tab) throws Exception {
        String html = page(admin, path);
        assertThat(active(tabs(html, "settings-tabs"))).as(path).containsExactly(tab);
        assertThat(active(menu(html, "nav-settings"))).as(path).containsExactly(tab);
        assertThat(active(menu(html, "nav-agent"))).as(path).isEmpty();
        assertThat(menuSummary(html, "nav-settings")).as(path).contains("class=\"nav-link active\"");
        assertThat(menuSummary(html, "nav-agent")).as(path).doesNotContain("active");
        assertThat(html).as(path).doesNotContain("id=\"agent-tabs\"");
    }

    @Test
    void theActiveTopLevelLinkCarriesAriaCurrent() throws Exception {
        for (String[] c : List.of(new String[] {"/", "Jobs"}, new String[] {"/batches", "Batches"},
                new String[] {"/templates", "Templates"}, new String[] {"/history", "Journal"})) {
            String html = page(admin, c[0]);
            List<Item> top = items(block(html, "<ul class=\"navbar-nav", "<details"));
            assertThat(top).as(c[0]).hasSize(4);
            assertThat(top.stream().filter(Item::active).map(Item::label).toList()).as(c[0]).containsExactly(c[1]);
            assertThat(html.split("aria-current=\"page\"", -1)).as(c[0] + ": one current page").hasSize(2);
        }
        String settings = page(admin, "/settings");
        assertThat(settings.split("aria-current=\"page\"", -1)).as("menu item and tab").hasSize(3);
    }

    @Test
    void otherScreensHighlightNeitherMenu() throws Exception {
        for (String path : List.of("/", "/batches", "/templates", "/history")) {
            String html = page(admin, path);
            assertThat(active(menu(html, "nav-agent"))).as(path).isEmpty();
            assertThat(active(menu(html, "nav-settings"))).as(path).isEmpty();
            assertThat(html).as(path).doesNotContain("nav-tabs");
        }
    }
}
