package io.jgw.web.api;

import io.jgw.core.JournalEntry;
import io.jgw.core.SecretLeakDetector;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Keeps the Jenkins token, its Basic credential and agent tokens out of what the gateway records and shows about
 * build parameters (invariant 1, decision C29). A parameter value or batch name is text someone typed; when it
 * contains one of these secrets, the journal record and the batch page get {@link #WITHHELD} in its place. The value
 * itself is untouched where it is needed to run the build: what is sent to Jenkins and what a rerun uses.
 */
@Component
public class JournalSecrets {

    /** What a record or a page shows in place of a value that contains a gateway secret. */
    public static final String WITHHELD = "(withheld: contains the Jenkins token or an agent token)";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String WITHHELD_DOCUMENT = "{\"withheld\":true}";

    private final ObjectProvider<SecretLeakDetector> detector;

    public JournalSecrets(ObjectProvider<SecretLeakDetector> detector) {
        this.detector = detector;
    }

    /**
     * {@code entry} with every text that contains a gateway secret replaced: the job, build and error texts, each
     * parameter value, and each value inside the event document. Unchanged when nothing can be checked (the vault is
     * locked: such an entry carries no details).
     */
    public JournalEntry redact(JournalEntry entry) {
        SecretLeakDetector leaks = detector.getIfAvailable();
        if (leaks == null || entry == null) {
            return entry;
        }
        try {
            JournalEntry.Sensitive s = entry.sensitive();
            JournalEntry.Sensitive clean = s == null ? null
                    : new JournalEntry.Sensitive(values(leaks, s.parameters()), s.queueId(), document(leaks, s.document()));
            return new JournalEntry(entry.time(), entry.requestId(), entry.source(), entry.operation(),
                    text(leaks, entry.job()), text(leaks, entry.build()), entry.status(), entry.durationMs(),
                    text(leaks, entry.error()), clean, entry.batch());
        } catch (RuntimeException unavailable) {
            return entry;
        }
    }

    /** {@code values} for a page: each value that contains a gateway secret replaced by {@link #WITHHELD}. */
    public Map<String, String> forDisplay(Map<String, String> values) {
        SecretLeakDetector leaks = detector.getIfAvailable();
        if (leaks == null || values == null || values.isEmpty()) {
            return values;
        }
        try {
            return values(leaks, values);
        } catch (RuntimeException unavailable) {
            return values;
        }
    }

    private static Map<String, String> values(SecretLeakDetector leaks, Map<String, String> values) {
        Map<String, String> out = new LinkedHashMap<>();
        values.forEach((k, v) -> out.put(text(leaks, k), text(leaks, v)));
        return out;
    }

    private static String text(SecretLeakDetector leaks, String text) {
        return text != null && !text.isEmpty() && leaks.containsSecret(text) ? WITHHELD : text;
    }

    private static String document(SecretLeakDetector leaks, String document) {
        if (document == null || !leaks.containsSecret(document)) {
            return document;
        }
        try {
            JsonNode root = MAPPER.readTree(document);
            if (!clean(leaks, root)) {
                return WITHHELD_DOCUMENT;
            }
            String cleaned = MAPPER.writeValueAsString(root);
            return leaks.containsSecret(cleaned) ? WITHHELD_DOCUMENT : cleaned;
        } catch (RuntimeException notJson) {
            return WITHHELD_DOCUMENT;
        }
    }

    /** Replaces the texts with a secret inside {@code node}; {@code false} if a field name holds one. */
    private static boolean clean(SecretLeakDetector leaks, JsonNode node) {
        if (node instanceof ObjectNode o) {
            for (Map.Entry<String, JsonNode> p : new LinkedHashMap<>(o.properties().stream().collect(
                    LinkedHashMap<String, JsonNode>::new, (m, e) -> m.put(e.getKey(), e.getValue()), Map::putAll)).entrySet()) {
                if (leaks.containsSecret(p.getKey())) {
                    return false;
                }
                if (p.getValue().isString()) {
                    if (leaks.containsSecret(p.getValue().asString())) {
                        o.put(p.getKey(), WITHHELD);
                    }
                } else if (!clean(leaks, p.getValue())) {
                    return false;
                }
            }
        } else if (node instanceof ArrayNode a) {
            for (int i = 0; i < a.size(); i++) {
                JsonNode v = a.get(i);
                if (v.isString()) {
                    if (leaks.containsSecret(v.asString())) {
                        a.set(i, a.stringNode(WITHHELD));
                    }
                } else if (!clean(leaks, v)) {
                    return false;
                }
            }
        }
        return true;
    }
}
