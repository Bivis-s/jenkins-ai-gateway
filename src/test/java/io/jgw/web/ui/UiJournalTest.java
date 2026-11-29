package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

import io.jgw.history.JournalFilter;
import io.jgw.history.JournalQueryService;
import io.jgw.history.JournalRow;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MvcResult;

/** Admin UI events are journaled with source "ui", the non-secret subject, and never a secret. */
class UiJournalTest extends UiTestBase {

    @Autowired
    JournalQueryService journal;

    @Test
    void adminActionsAreJournaledWithoutSecrets() throws Exception {
        MockHttpSession admin = adminSession();
        String rule = "journal-" + System.nanoTime() + "/**";
        mvc.perform(post("/agent/access/add").session(admin).with(csrf()).param("pattern", rule).param("read", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        mvc.perform(post("/agent/access/delete").session(admin).with(csrf()).param("pattern", rule)
                .param("revision", Long.toString(revision())).param("masterPassword", "wrong password 42")).andReturn();
        mvc.perform(post("/settings/jenkins").session(admin).with(csrf()).param("url", fakeJenkinsUrl())
                .param("username", "journal-user").param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true")
                .param("revision", Long.toString(revision())).param("masterPassword", PASSWORD)).andReturn();
        // a test of unsaved values that cannot connect (nothing listens on port 1)
        MvcResult test = mvc.perform(post("/settings/jenkins/test").session(admin).with(csrf()).param("url", "http://127.0.0.1:1/")
                .param("username", "journal-user").param("apiToken", JENKINS_TOKEN).param("allowPlainHttp", "true"))
                .andReturn();
        assertThat(test.getResponse().getStatus()).isEqualTo(200);
        assertThat(body(test)).contains("Connection test failed.").doesNotContain(JENKINS_TOKEN);
        mvc.perform(post("/unlock").with(csrf()).param("masterPassword", "wrong password 43")).andReturn();

        List<JournalRow> rows = waitFor(5, "admin.");
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.rule.add") && r.job().equals(rule)
                && r.status().equals("OK") && r.source().equals("ui"));
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.rule.delete") && r.job().equals(rule)
                && r.status().equals("UNAUTHORIZED"));
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.jenkins.update") && r.status().equals("OK"));
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.jenkins.save-test") && r.status().equals("OK"));
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.jenkins.test")
                && r.status().equals("UPSTREAM_ERROR") && r.error() != null);
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.signin") && r.status().equals("UNAUTHORIZED"));
        assertThat(rows).anyMatch(r -> r.operation().equals("admin.signin") && r.status().equals("OK"));
        for (JournalRow r : rows) {
            String all = String.join("|", String.valueOf(r.job()), String.valueOf(r.error()), r.source(), r.operation());
            assertThat(all).doesNotContain(PASSWORD).doesNotContain("wrong password").doesNotContain(JENKINS_TOKEN);
        }
        // the History screen lists them
        String history = page(admin, "/history?source=ui");
        assertThat(history).contains("admin.rule.add").contains(rule);
    }

    private List<JournalRow> waitFor(int atLeast, String prefix) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<JournalRow> rows;
        do {
            rows = journal.search(JournalFilter.all().withSource("ui"), 500, 0).rows().stream()
                    .filter(r -> r.operation().startsWith(prefix)).toList();
            if (rows.size() >= atLeast && rows.stream().anyMatch(r -> r.operation().equals("admin.jenkins.test"))
                    && rows.stream().anyMatch(r -> r.operation().equals("admin.signin") && !r.status().equals("OK"))) {
                return rows;
            }
            Thread.sleep(50);
        } while (System.currentTimeMillis() < deadline);
        return rows;
    }
}
