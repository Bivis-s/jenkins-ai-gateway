package io.jgw.history;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes exported journal records as CSV (RFC 4180) or JSON Lines. Fields, in this order: {@code time} (UTC, ISO
 * 8601), {@code requestId}, {@code source}, {@code operation}, {@code job}, {@code build}, {@code batch},
 * {@code status}, {@code durationMs}, {@code error}, {@code details}. The details are the decrypted parameters, queue id
 * and batch document as one JSON object, {@code null} when the record has none, or the text
 * {@value #UNAVAILABLE} when they cannot be decrypted (vault locked now or at the time, failed authentication).
 *
 * <p>CSV cells that a spreadsheet would read as a formula (starting with {@code = + - @}, a tab or a carriage return,
 * also after leading spaces) get a leading apostrophe, so opening the file never runs anything.
 */
final class JournalExportWriter {

    static final String UNAVAILABLE = "unavailable";
    static final List<String> FIELDS = List.of("time", "requestId", "source", "operation", "job", "build", "batch",
            "status", "durationMs", "error", "details");

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** One exported record. {@code details}: {@code null} = none, else the details object or the text node. */
    record Row(Instant time, String requestId, String source, String operation, String job, String build, Long batch,
               String status, long durationMs, String error, JsonNode details) {
    }

    private final JournalExportFormat format;
    private final Writer out;

    JournalExportWriter(JournalExportFormat format, OutputStream out) {
        this.format = format;
        this.out = new OutputStreamWriter(out, StandardCharsets.UTF_8);
    }

    /** The CSV header row; nothing for JSON Lines. */
    void header() throws IOException {
        if (format == JournalExportFormat.CSV) {
            for (int i = 0; i < FIELDS.size(); i++) {
                if (i > 0) {
                    out.write(',');
                }
                out.write(FIELDS.get(i));
            }
            out.write("\r\n");
        }
    }

    void write(Row r) throws IOException {
        String time = DateTimeFormatter.ISO_INSTANT.format(r.time());
        if (format == JournalExportFormat.JSONL) {
            ObjectNode o = NODES.objectNode();
            o.put("time", time);
            o.put("requestId", r.requestId());
            o.put("source", r.source());
            o.put("operation", r.operation());
            o.put("job", r.job());
            o.put("build", r.build());
            o.put("batch", r.batch());
            o.put("status", r.status());
            o.put("durationMs", r.durationMs());
            o.put("error", r.error());
            o.set("details", r.details() == null ? NODES.nullNode() : r.details());
            out.write(MAPPER.writeValueAsString(o));
            out.write('\n');
            return;
        }
        String details = r.details() == null ? null
                : r.details().isString() ? r.details().asString() : MAPPER.writeValueAsString(r.details());
        String[] cells = {time, r.requestId(), r.source(), r.operation(), r.job(), r.build(),
                r.batch() == null ? null : r.batch().toString(), r.status(), Long.toString(r.durationMs()), r.error(),
                details};
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.write(',');
            }
            out.write(csvCell(cells[i]));
        }
        out.write("\r\n");
    }

    void flush() throws IOException {
        out.flush();
    }

    /**
     * The details object of a decrypted record: {@code parameters} (sorted), {@code queueId} and {@code document}
     * (the batch event's JSON, or its text if it is not valid JSON), each only when present; {@code null} when there
     * is nothing.
     */
    static JsonNode details(Map<String, String> parameters, Long queueId, String document) {
        ObjectNode o = NODES.objectNode();
        if (parameters != null && !parameters.isEmpty()) {
            ObjectNode p = o.putObject("parameters");
            new TreeMap<>(parameters).forEach(p::put);
        }
        if (queueId != null) {
            o.put("queueId", queueId);
        }
        if (document != null) {
            JsonNode doc;
            try {
                doc = MAPPER.readTree(document);
            } catch (RuntimeException e) {
                doc = NODES.stringNode(document);
            }
            o.set("document", doc);
        }
        return o.isEmpty() ? null : o;
    }

    /** The marker of details that exist but cannot be decrypted. */
    static JsonNode unavailable() {
        return NODES.stringNode(UNAVAILABLE);
    }

    /** One RFC 4180 cell: formula-safe, quoted when it contains a comma, quote, CR or LF. */
    static String csvCell(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String v = formulaSafe(value);
        boolean quote = v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0;
        return quote ? '"' + v.replace("\"", "\"\"") + '"' : v;
    }

    /** Prefixes {@code '} to a value a spreadsheet would treat as a formula. */
    static String formulaSafe(String v) {
        int i = 0;
        while (i < v.length() && v.charAt(i) == ' ') {
            i++;
        }
        if (i < v.length()) {
            char c = v.charAt(i);
            if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r' || c == '\n') {
                return "'" + v;
            }
        }
        return v;
    }
}
