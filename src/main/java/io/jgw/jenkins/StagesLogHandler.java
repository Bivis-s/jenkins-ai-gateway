package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.OperationCatalog;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * {@code stages.log}: the stage id must be one of the build's stages in {@code wfapi/describe} (so a node of some
 * other build or an arbitrary flow node cannot be requested). Jenkins keeps no log on the stage node itself; the
 * text is assembled from the {@code wfapi/log} of each of its {@code stageFlowNodes} in order (at most
 * {@value #MAX_NODES} nodes). Lines are cleaned like {@code logs.get}; only the last {@code maxBytes} are kept.
 *
 * <p>The stage is selected by id, by the alias {@value OperationCatalog#STAGE_FIRST_FAILED} (first stage in build
 * order with status {@code FAILED}) or by exact name (compared with the cleaned name that {@code stages.list}
 * shows). Several stages with that name: {@code AMBIGUOUS} (409) listing the candidates. Nothing selected:
 * {@code NOT_FOUND} listing the build's stages. The selected stage goes into {@code X-Gateway-Stage-*} headers
 * (the name percent-encoded, since header values must be ASCII and must not carry CR/LF).
 */
@Component
public class StagesLogHandler extends JenkinsOperationHandler {

    static final int MAX_NODES = 200;

    public StagesLogHandler(JenkinsClientFactory clients) {
        super("stages.log", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        int maxBytes = (int) Math.min(request.params().integer("maxBytes").orElse((long) context.limits().logChunkBytes()),
                context.limits().logChunkBytes());
        Stages.Run run = Stages.describe(s, job, ref);
        Selected selected = select(run, request.params().string("stage").orElse(null),
                request.params().string("stageName").orElse(null));
        String stage = selected.id();
        StageText log = read(s, job, run.number(), stage, maxBytes, Stages.finished(run.describe()));
        byte[] body = log.body();
        Map<String, String> h = new LinkedHashMap<>();
        h.put(GatewayHeaders.STAGE_ID, stage);
        h.put(GatewayHeaders.STAGE_NAME, encodeHeader(selected.name()));
        if (selected.status() != null) {
            h.put(GatewayHeaders.STAGE_STATUS, selected.status());
        }
        h.put(GatewayHeaders.TRUNCATED, Boolean.toString(log.truncated()));
        // Header values are not covered by the body scan: the stage name comes from Jenkins.
        s.requireNoSecret(selected.name().getBytes(StandardCharsets.UTF_8), 0,
                selected.name().getBytes(StandardCharsets.UTF_8).length);
        return new OperationResult.StreamResult("text/plain; charset=utf-8", h, null, body.length, out -> out.write(body));
    }

    /** The cleaned tail of a stage's log as UTF-8 (at most {@code maxBytes}), secret-scanned. */
    record StageText(byte[] body, boolean truncated) {
    }

    /**
     * Reads the log of stage {@code stage} of build {@code number}: the stage node's {@code stageFlowNodes} (at most
     * {@value #MAX_NODES}) in order, each node's {@code wfapi/log} cleaned like {@code logs.get}, keeping only the last
     * {@code maxBytes}. The caller must have checked that {@code stage} is one of the build's stages
     * ({@link #select}). Shared by {@code stages.log} and the admin UI's stage log ({@link JenkinsPortImpl#stageLog}).
     *
     * <p>Cut ends of a node's text never carry part of a secret (decision D12): when Jenkins sends only the end of a
     * long node log ({@code hasMore}), its first, partial line is left out (it may begin inside a secret); and of a
     * node that is still running (neither the build, from {@code wfapi/describe} read earlier, nor the node, from the
     * stage's {@code wfapi/describe} read before its log, has a final status) the bytes that
     * {@link io.jgw.core.SecretLeakDetector#holdBack} names at the end of its text are held back.
     *
     * @param runFinished the build's {@code wfapi/describe} status, read before the logs, is final
     */
    static StageText read(JenkinsSession s, JobName job, int number, String stage, int maxBytes, boolean runFinished) {
        JsonNode stageNode = s.getJson(Stages.nodePath(job, number, stage) + "/wfapi/describe",
                "The build has no stage with this id.");
        boolean truncated = false;
        // keep only the tail: a ring of cleaned lines bounded by maxBytes
        ArrayDeque<String> ring = new ArrayDeque<>();
        long ringBytes = 0;
        boolean[] cut = new boolean[1];
        int nodes = 0;
        for (JsonNode flow : Json.array(stageNode, "stageFlowNodes")) {
            if (++nodes > MAX_NODES) {
                truncated = true;
                break;
            }
            String id = Json.text(flow, "id");
            if (id == null) {
                continue;
            }
            JsonNode log = s.getJsonIfFound(Stages.nodePath(job, number, id) + "/wfapi/log").orElse(null);
            if (log == null) {
                continue;
            }
            String text = Json.text(log, "text");
            if (Json.bool(log, "hasMore")) {
                truncated = true;
                text = withoutFirstLine(text); // Jenkins sent only the end of the node's log
            }
            if (!runFinished && !Stages.finished(flow)) {
                text = withoutLiveEnd(s, text);
            }
            if (text == null || text.isEmpty()) {
                continue;
            }
            String[] lines = text.split("\r?\n", -1);
            int count = text.endsWith("\n") ? lines.length - 1 : lines.length;
            for (int i = 0; i < count; i++) {
                String line = ConsoleLog.outputLine(LogText.clean(lines[i]), false, cut);
                ring.addLast(line);
                ringBytes += LogText.utf8Length(line) + 1;
                while (ringBytes > maxBytes && ring.size() > 1) {
                    ringBytes -= LogText.utf8Length(ring.removeFirst()) + 1;
                    truncated = true;
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String l : ring) {
            sb.append(l).append('\n');
        }
        boolean[] capped = new boolean[1];
        byte[] body = LogText.utf8Capped(sb.toString(), maxBytes, capped);
        s.requireNoSecret(body, 0, body.length);
        return new StageText(body, truncated || cut[0] || capped[0]);
    }

    /**
     * The text after its first line feed (empty if there is none): Jenkins cut the start of a long node log at an
     * arbitrary character, possibly inside a secret, and the gateway does not pass on the rest of that line.
     */
    static String withoutFirstLine(String text) {
        if (text == null) {
            return null;
        }
        int lf = text.indexOf('\n');
        return lf < 0 ? "" : text.substring(lf + 1);
    }

    /**
     * The text of a running node without the bytes that may be the beginning of a secret the build is printing right
     * now ({@link JenkinsSession#holdBack}, on the UTF-8 bytes the scanner sees), ending where
     * {@link ConsoleLog#liveEnd} allows. They come in a later call, completed by the rest of the output.
     */
    static String withoutLiveEnd(JenkinsSession s, String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        int end = ConsoleLog.liveEnd(b, b.length - s.holdBack(b, 0, b.length));
        return new String(b, 0, end, StandardCharsets.UTF_8);
    }

    /** At most this many stages are listed in an error hint. */
    static final int MAX_HINT_STAGES = 30;
    /** Stage names in an error hint are cut to this many characters. */
    static final int MAX_HINT_NAME = 80;

    record Selected(String id, String name, String status) {
    }

    private record Candidate(String id, String name, String status) {
        String describe() {
            return "id=" + id + " name=\"" + cut(name) + "\" status=" + (status == null ? "UNKNOWN" : status);
        }
    }

    static Selected select(Stages.Run run, String stage, String stageName) {
        List<Candidate> all = new ArrayList<>();
        for (JsonNode st : Json.array(run.describe(), "stages")) {
            String id = Json.text(st, "id");
            if (id == null || !Stages.NODE_ID.matcher(id).matches()) {
                continue; // stages.list shows no id for these, so they cannot be selected
            }
            String name = LogText.cleanMultiline(Json.text(st, "name"));
            all.add(new Candidate(id, name == null ? "" : name, StagesListHandler.status(Json.text(st, "status"))));
        }
        List<Candidate> matches;
        String field;
        String what;
        if (stageName != null) {
            field = "stageName";
            what = "The build has no stage with this name.";
            matches = all.stream().filter(c -> c.name().equals(stageName)).toList();
        } else if (OperationCatalog.STAGE_FIRST_FAILED.equals(stage)) {
            field = "stage";
            what = "The build has no stage with status FAILED.";
            matches = all.stream().filter(c -> "FAILED".equals(c.status())).limit(1).toList();
        } else {
            field = "stage";
            what = "The build has no stage with this id.";
            matches = all.stream().filter(c -> c.id().equals(stage)).limit(1).toList();
        }
        if (matches.isEmpty()) {
            throw new GatewayException(ErrorCode.NOT_FOUND, what, field, all.isEmpty()
                    ? "The build has no stages (yet)."
                    : "Stages of build " + run.number() + ": " + list(all) + ". Pass one of these ids as stage.");
        }
        if (matches.size() > 1) {
            throw new GatewayException(ErrorCode.AMBIGUOUS, matches.size() + " stages of build " + run.number()
                    + " have this name.", field, "Candidates: " + list(matches) + ". Repeat the call with stage=<id>.");
        }
        Candidate c = matches.getFirst();
        return new Selected(c.id(), c.name(), c.status());
    }

    private static String list(List<Candidate> candidates) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Candidate c : candidates) {
            if (n == MAX_HINT_STAGES) {
                sb.append("; ... ").append(candidates.size() - n).append(" more (see stages.list)");
                break;
            }
            sb.append(n++ == 0 ? "" : "; ").append(c.describe());
        }
        return sb.toString();
    }

    private static String cut(String name) {
        String oneLine = name.replace('\n', ' ').replace('\r', ' ');
        return oneLine.length() <= MAX_HINT_NAME ? oneLine : oneLine.substring(0, MAX_HINT_NAME) + "...";
    }

    /** Longest encoded stage name header; longer names are cut at a character boundary. */
    static final int MAX_ENCODED_NAME = 1000;

    /**
     * Percent-encodes UTF-8 except RFC 3986 unreserved characters: the result is printable ASCII without CR/LF, at
     * most {@value #MAX_ENCODED_NAME} characters (cut between characters, never inside an escape).
     */
    static String encodeHeader(String value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            StringBuilder one = new StringBuilder();
            for (byte b : new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8)) {
                int c = b & 0xff;
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.'
                        || c == '_' || c == '~') {
                    one.append((char) c);
                } else {
                    one.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                            .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
                }
            }
            if (sb.length() + one.length() > MAX_ENCODED_NAME) {
                break;
            }
            sb.append(one);
        }
        return sb.toString();
    }
}
