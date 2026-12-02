package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.RiskClass;
import io.jgw.vault.CreatedAgentToken;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code me.get} / {@code me.journal} in the full application with the real vault and the real SQLite journal
 * (decision C18): a token sees its own entries only - not another token's, not the administrator's, and not those of
 * an earlier, revoked token with the same name - and its expiry comes from the vault.
 */
class AgentSelfAppTest extends UiTestBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private MvcResult api(String token, String target) throws Exception {
        return mvc.perform(get(target).header("Authorization", "Bearer " + token)).andReturn();
    }

    private JsonNode apiJson(String token, String target) throws Exception {
        MvcResult r = api(token, target);
        assertThat(r.getResponse().getStatus()).as(target + ": " + body(r)).isEqualTo(200);
        return JSON.readTree(body(r));
    }

    /** Journal writes are asynchronous: waits until {@code token} sees at least {@code n} entries. */
    private JsonNode journalOf(String token, String query, int n) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        JsonNode r;
        do {
            r = apiJson(token, "/api/v1/me/journal" + query).get("result");
            if (r.get("entries").size() >= n) {
                return r;
            }
            Thread.sleep(50);
        } while (System.currentTimeMillis() < deadline);
        return r;
    }

    private static List<String> values(JsonNode entries, String field) {
        List<String> out = new ArrayList<>();
        entries.forEach(e -> out.add(e.get(field).isNull() ? null : e.get(field).asString()));
        return out;
    }

    @Test
    void eachTokenSeesOnlyItsOwnJournalAndItsOwnExpiry() throws Exception {
        ensureUnlocked();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), RiskClass.READ,
                List.of("me.get", "me.journal"), true);
        if (view().operations().stream().anyMatch(o -> o.id().equals("builds.list") && o.enabled())) {
            vault.setOperationEnabled(PASSWORD.toCharArray(), revision(), "builds.list", false);
        }
        java.time.Instant expiry = java.time.Instant.now().plus(java.time.Duration.ofDays(3));
        CreatedAgentToken a = vault.createAgentToken(PASSWORD.toCharArray(), revision(), "self-a-" + suffix, expiry, true);
        CreatedAgentToken b = vault.createAgentToken(PASSWORD.toCharArray(), revision(), "self-b-" + suffix, null, true);

        JsonNode meA = apiJson(a.plaintext(), "/api/v1/me").get("result");
        assertThat(meA.get("token").get("name").asString()).isEqualTo("self-a-" + suffix);
        assertThat(meA.get("token").get("expiresAt").asString()).isEqualTo(expiry.toString());
        assertThat(meA.get("token").get("createdAt").isNull()).isFalse();
        assertThat(meA.get("enabledOperations").toString()).contains("me.get").contains("me.journal");
        assertThat(apiJson(b.plaintext(), "/api/v1/me").get("result").get("token").get("expiresAt").isNull()).isTrue();

        // A: one refusal; B: two refusals with a recognizable job
        assertThat(api(a.plaintext(), "/api/v1/builds?job=only-a/" + suffix).getResponse().getStatus()).isEqualTo(403);
        assertThat(api(b.plaintext(), "/api/v1/builds?job=only-b/" + suffix).getResponse().getStatus()).isEqualTo(403);
        assertThat(api(b.plaintext(), "/api/v1/builds?job=only-b/" + suffix).getResponse().getStatus()).isEqualTo(403);

        JsonNode ja = journalOf(a.plaintext(), "?operation=builds.list", 1);
        assertThat(ja.get("available").asBoolean()).isTrue();
        assertThat(values(ja.get("entries"), "job")).containsExactly("only-a/" + suffix);
        assertThat(values(ja.get("entries"), "status")).containsExactly("FORBIDDEN");
        JsonNode jb = journalOf(b.plaintext(), "?operation=builds.list&status=FORBIDDEN", 2);
        assertThat(values(jb.get("entries"), "job")).containsExactly("only-b/" + suffix, "only-b/" + suffix);
        // the whole journal of A: own me.get and builds.list calls only, never B's jobs or admin events
        JsonNode allA = journalOf(a.plaintext(), "?limit=500", 2);
        assertThat(allA.toString()).doesNotContain("only-b/").doesNotContain("admin.").doesNotContain("self-b-");
        assertThat(values(allA.get("entries"), "operation")).contains("me.get", "builds.list");

        // a revoked token's name reused by a new token: the old entries are not shown to the new token
        vault.revokeAgentToken(PASSWORD.toCharArray(), revision(), a.id());
        assertThat(api(a.plaintext(), "/api/v1/me").getResponse().getStatus()).isEqualTo(401);
        Thread.sleep(5); // creation time strictly after the old entries
        CreatedAgentToken a2 = vault.createAgentToken(PASSWORD.toCharArray(), revision(), "self-a-" + suffix, null, true);
        JsonNode fresh = apiJson(a2.plaintext(), "/api/v1/me/journal?operation=builds.list").get("result");
        assertThat(fresh.get("entries").size()).isZero();
    }

    @Test
    void disabledSelfOperationsAreRefused() throws Exception {
        ensureUnlocked();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        CreatedAgentToken t = vault.createAgentToken(PASSWORD.toCharArray(), revision(), "self-off-" + suffix, null, true);
        vault.setOperationsEnabled(PASSWORD.toCharArray(), revision(), RiskClass.READ,
                List.of("me.get", "me.journal"), false);
        assertThat(api(t.plaintext(), "/api/v1/me").getResponse().getStatus()).isEqualTo(403);
        assertThat(api(t.plaintext(), "/api/v1/me/journal").getResponse().getStatus()).isEqualTo(403);
    }
}
