package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.vault.VaultStatus;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/**
 * First-run setup through the UI (acceptance criterion 14). Own context (fresh, uninitialized vault);
 * the whole flow is one test because setup can happen only once per data directory.
 */
@SpringBootTest(properties = {"gateway.data-dir=build/test-data/ui-setup-${random.uuid}", "jgw.test.context=setup"})
class UiSetupTest extends UiTestBase {

    @Test
    void setupFlow() throws Exception {
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        String code = Files.readString(vault.setupCodeFile(), StandardCharsets.US_ASCII).strip();

        // before setup everything leads to the setup page
        for (String path : ADMIN_PAGES) {
            MvcResult r = mvc.perform(get(path)).andReturn();
            assertThat(r.getResponse().getRedirectedUrl()).as(path).startsWith("/setup");
        }
        assertThat(mvc.perform(get("/unlock")).andReturn().getResponse().getRedirectedUrl()).isEqualTo("/setup");

        MvcResult page = mvc.perform(get("/setup")).andReturn();
        String html = body(page);
        assertThat(page.getResponse().getStatus()).isEqualTo(200);
        assertThat(html).contains("the agent has no access to Docker").contains("docker ps")
                .contains("docker compose exec jenkins-gateway cat /data/setup-code")
                .contains("name=\"dockerConfirmed\"").contains("name=\"_csrf\"").doesNotContain(code);
        assertThat(html).containsPattern("<input[^>]*type=\"checkbox\"[^>]*name=\"dockerConfirmed\"[^>]*required");
        assertThat(html).contains("no agent with access to").contains("before I create an agent token")
                .contains("asks for it on every token");
        assertDockerCheckPrompt(html);
        assertPageIdentityNote(html);
        assertCspClean(html, "/setup");

        // wrong code
        MvcResult wrongCode = setup("WRONG-CODE-0000", "a good long password", true);
        assertThat(wrongCode.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(wrongCode)).contains("Wrong setup code.").doesNotContain("a good long password");
        // short password
        MvcResult shortPw = setup(code, "short", true);
        assertThat(shortPw.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(shortPw)).contains("at least 12 characters");
        // missing Docker confirmation: enforced by the vault
        MvcResult noDocker = setup(code, "a good long password", false);
        assertThat(noDocker.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(noDocker)).contains("Confirm that the agent has no access to Docker");
        // confirmation mismatch (vault not called)
        MvcResult mismatch = mvc.perform(post("/setup").with(csrf()).param("setupCode", code)
                .param("masterPassword", "a good long password").param("confirmPassword", "a good long passwort")
                .param("dockerConfirmed", "true")).andReturn();
        assertThat(mismatch.getResponse().getStatus()).isEqualTo(400);
        // without CSRF
        assertThat(mvc.perform(post("/setup").param("setupCode", code).param("masterPassword", PASSWORD)
                .param("confirmPassword", PASSWORD).param("dockerConfirmed", "true")).andReturn().getResponse().getStatus())
                .isEqualTo(403);
        assertThat(vault.status()).isEqualTo(VaultStatus.UNINITIALIZED);
        assertThat(Files.exists(vault.setupCodeFile())).isTrue();

        // success: vault unlocked, admin session established, setup code file gone
        MockHttpSession pre = new MockHttpSession();
        MvcResult ok = mvc.perform(post("/setup").session(pre).with(csrf()).param("setupCode", code)
                .param("masterPassword", PASSWORD).param("confirmPassword", PASSWORD).param("dockerConfirmed", "true"))
                .andReturn();
        assertThat(ok.getResponse().getStatus()).isEqualTo(302);
        assertThat(ok.getResponse().getRedirectedUrl()).isEqualTo("/settings/jenkins");
        assertThat(vault.status()).isEqualTo(VaultStatus.UNLOCKED);
        assertThat(Files.exists(vault.setupCodeFile())).isFalse();
        assertThat(pre.isInvalid()).isTrue();
        MockHttpSession admin = (MockHttpSession) ok.getRequest().getSession(false);
        MvcResult jenkins = mvc.perform(get("/settings/jenkins").session(admin).flashAttrs(ok.getFlashMap())).andReturn();
        assertThat(jenkins.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(jenkins)).contains("Setup complete");
        // everything is disabled after setup
        assertThat(view().operations()).noneMatch(o -> o.enabled());
        // setup cannot run twice
        MvcResult again = setup(code, "another good password", true);
        assertThat(again.getResponse().getRedirectedUrl()).isEqualTo("/unlock");
        assertThat(mvc.perform(get("/setup")).andReturn().getResponse().getRedirectedUrl()).isEqualTo("/unlock");
    }

    private MvcResult setup(String code, String password, boolean docker) throws Exception {
        var b = post("/setup").with(csrf()).param("setupCode", code).param("masterPassword", password)
                .param("confirmPassword", password);
        if (docker) {
            b = b.param("dockerConfirmed", "true");
        }
        return mvc.perform(b).andReturn();
    }
}
