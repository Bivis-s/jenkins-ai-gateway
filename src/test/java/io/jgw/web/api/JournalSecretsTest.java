package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.JournalEntry;
import io.jgw.core.SecretLeakDetector;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** Decision C29: gateway secrets never reach a journal entry or a displayed value. */
class JournalSecretsTest {

    private static final String SECRET = "11aabbccddeeff00112233445566778899";
    private static final SecretLeakDetector LEAKS = detector(false);

    /** A detector that knows {@link #SECRET}, or one that fails like the detector of a locked vault. */
    private static SecretLeakDetector detector(boolean locked) {
        return new SecretLeakDetector() {
            @Override
            public Scanner newScanner() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int maxSecretBytes() {
                return SECRET.length();
            }

            @Override
            public boolean containsSecret(CharSequence text) {
                if (locked) {
                    throw new IllegalStateException("locked");
                }
                return text.toString().contains(SECRET);
            }
        };
    }

    private static JournalSecrets secrets(SecretLeakDetector detector) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (detector != null) {
            beans.addBean("detector", detector);
        }
        return new JournalSecrets(beans.getBeanProvider(SecretLeakDetector.class));
    }

    private static JournalEntry entry(String job, String error, JournalEntry.Sensitive s) {
        return new JournalEntry(Instant.EPOCH, "r-1", "agent:ci", "builds.trigger", job, "7", ErrorCode.FORBIDDEN, 5, error,
                s, 3L);
    }

    @Test
    void everyTextWithASecretIsReplacedAndTheRestIsKept() {
        String doc = "{\"batch\":3,\"name\":\"n " + SECRET + "\",\"runs\":[{\"job\":\"team/app\",\"values\":{\"A\":\"ok\","
                + "\"B\":\"x" + SECRET + "y\"},\"tags\":[\"t\",\"" + SECRET + "\"]}]}";
        JournalEntry out = secrets(LEAKS).redact(entry("team/" + SECRET, "failed for " + SECRET,
                new JournalEntry.Sensitive(Map.of("A", "ok", "B", SECRET), 9L, doc)));
        assertThat(out.toString() + out.sensitive().parameters() + out.sensitive().document()).doesNotContain(SECRET);
        assertThat(out.job()).isEqualTo(JournalSecrets.WITHHELD);
        assertThat(out.error()).isEqualTo(JournalSecrets.WITHHELD);
        assertThat(out.build()).isEqualTo("7");
        assertThat(out.batch()).isEqualTo(3L);
        assertThat(out.sensitive().queueId()).isEqualTo(9L);
        assertThat(out.sensitive().parameters()).containsEntry("A", "ok").containsEntry("B", JournalSecrets.WITHHELD);
        assertThat(out.sensitive().document()).contains("\"batch\":3").contains("\"job\":\"team/app\"")
                .contains("\"A\":\"ok\"").contains("\"B\":\"" + JournalSecrets.WITHHELD + "\"")
                .contains("[\"t\",\"" + JournalSecrets.WITHHELD + "\"]");
    }

    @Test
    void aDocumentThatCannotBeCleanedIsWithheldAsAWhole() {
        JournalSecrets s = secrets(LEAKS);
        assertThat(s.redact(entry("j", null, new JournalEntry.Sensitive(Map.of(), null, "not json " + SECRET)))
                .sensitive().document()).isEqualTo("{\"withheld\":true}");
        assertThat(s.redact(entry("j", null, new JournalEntry.Sensitive(Map.of(), null, "{\"" + SECRET + "\":1}")))
                .sensitive().document()).isEqualTo("{\"withheld\":true}");
    }

    @Test
    void anEntryWithoutSecretsIsUnchangedAndSoIsEverythingWithoutADetector() {
        JournalEntry clean = entry("team/app", "refused", new JournalEntry.Sensitive(Map.of("A", "ok"), 1L, "{\"a\":\"b\"}"));
        assertThat(secrets(LEAKS).redact(clean)).isEqualTo(clean);
        JournalEntry dirty = entry("team/app", SECRET, null);
        assertThat(secrets(null).redact(dirty)).isSameAs(dirty);
        assertThat(secrets(detector(true)).redact(dirty)).isSameAs(dirty);
    }

    @Test
    void displayedValuesGetThePlaceholder() {
        assertThat(secrets(LEAKS).forDisplay(Map.of("A", "ok", "B", "x" + SECRET)))
                .containsEntry("A", "ok").containsEntry("B", JournalSecrets.WITHHELD);
        assertThat(secrets(null).forDisplay(Map.of("B", SECRET))).containsEntry("B", SECRET);
    }
}
