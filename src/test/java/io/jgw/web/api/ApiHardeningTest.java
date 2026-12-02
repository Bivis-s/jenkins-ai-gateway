package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JournalEntry;
import io.jgw.core.MutationTracker;
import io.jgw.core.OperationCatalog;
import io.jgw.core.ParamValidator;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.SecretScanner;
import io.jgw.core.ValidatedParams;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Hardening of the API layer: request encoding, journal flood bounds, secret-scanner oracle, mutation-after-lock. */
class ApiHardeningTest {

    // ------------------------------------------------------------------ A9: strict UTF-8 request bodies

    private final StrictJsonReader reader = new StrictJsonReader();

    private GatewayException parseFailure(byte[] body) {
        try {
            reader.parse(body);
        } catch (GatewayException e) {
            return e;
        }
        throw new AssertionError("expected a GatewayException");
    }

    @Test
    void jsonBodyMustBeUtf8WithoutBom() {
        String json = "{\"job\":\"team/app\"}";
        assertThat(reader.parse(json.getBytes(StandardCharsets.UTF_8))).containsEntry("job", "team/app");
        assertThat(reader.parse("{\"j\":\"é\"}".getBytes(StandardCharsets.UTF_8))).containsEntry("j", "é");
        byte[] utf8Bom = concat(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, json.getBytes(StandardCharsets.UTF_8));
        List<byte[]> bad = List.of(
                utf8Bom,
                json.getBytes(StandardCharsets.UTF_16BE),
                json.getBytes(StandardCharsets.UTF_16LE),
                json.getBytes(StandardCharsets.UTF_16), // with BOM
                json.getBytes(java.nio.charset.Charset.forName("UTF-32BE")),
                json.getBytes(java.nio.charset.Charset.forName("UTF-32LE")),
                "{\"j\":\"é\"}".getBytes(StandardCharsets.ISO_8859_1), // lone 0xE9: malformed UTF-8
                new byte[]{'{', '"', 'j', '"', ':', '"', (byte) 0xC0, (byte) 0xAF, '"', '}'}, // overlong '/'
                new byte[]{'{', '"', 'j', '"', ':', '"', (byte) 0xED, (byte) 0xA0, (byte) 0x80, '"', '}'}); // surrogate
        for (byte[] b : bad) {
            GatewayException e = parseFailure(b);
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
            assertThat(e.field()).isEqualTo("body");
        }
        assertThat(parseFailure(utf8Bom).getMessage()).contains("UTF-8").contains("byte order mark");
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    // ------------------------------------------------------------------ A1: per-token journal flood bounds

    private static ApiCall call(String tokenId) {
        ApiCall c = new ApiCall();
        c.authenticated(new AgentPrincipal("agent-" + tokenId, tokenId));
        return c;
    }

    @Test
    void agentRefusalsAreBoundedPerTokenAndSummarized() {
        List<JournalEntry> written = new ArrayList<>();
        AtomicLong now = new AtomicLong(0);
        ApiJournal journal = new ApiJournal(() -> written::add, now::get);
        int total = ApiJournal.AGENT_REFUSALS_PER_WINDOW + 40;
        for (int i = 0; i < total; i++) {
            journal.agent(call("t1"), new ApiJournal.Outcome("jobs.get", "x/" + i, null, ErrorCode.FORBIDDEN, "no", null));
        }
        assertThat(written).hasSize(ApiJournal.AGENT_REFUSALS_PER_WINDOW);
        // another token has its own budget; successes of the same token too
        journal.agent(call("t2"), new ApiJournal.Outcome("jobs.get", "x", null, ErrorCode.FORBIDDEN, "no", null));
        journal.agent(call("t1"), new ApiJournal.Outcome("jobs.get", "x", null, null, null, null));
        assertThat(written).hasSize(ApiJournal.AGENT_REFUSALS_PER_WINDOW + 2);
        // the next refusal of t1 after the window writes one summary with the count, then itself
        now.addAndGet(61_000);
        journal.agent(call("t1"), new ApiJournal.Outcome("jobs.get", "y", null, ErrorCode.FORBIDDEN, "no", null));
        JournalEntry summary = written.get(written.size() - 2);
        assertThat(summary.operation()).isEqualTo(ApiJournal.AGENT_SUMMARY_OPERATION);
        assertThat(summary.source()).isEqualTo("agent:agent-t1");
        assertThat(summary.status()).isEqualTo(ErrorCode.FORBIDDEN);
        assertThat(summary.error()).startsWith("40 further");
        assertThat(written.getLast().job()).isEqualTo("y");
    }

    @Test
    void agentSuccessesAreBoundedPerToken() {
        List<JournalEntry> written = new ArrayList<>();
        ApiJournal journal = new ApiJournal(() -> written::add, () -> 0L);
        for (int i = 0; i < ApiJournal.AGENT_SUCCESSES_PER_WINDOW + 10; i++) {
            journal.agent(call("t1"), new ApiJournal.Outcome("jobs.get", "x", null, null, null, null));
        }
        assertThat(written).hasSize(ApiJournal.AGENT_SUCCESSES_PER_WINDOW);
    }

    @Test
    void importantOutcomesAreAlwaysJournaledIndividually() {
        List<JournalEntry> written = new ArrayList<>();
        ApiJournal journal = new ApiJournal(() -> written::add, () -> 0L);
        for (int i = 0; i < ApiJournal.AGENT_REFUSALS_PER_WINDOW; i++) {
            journal.agent(call("t1"), new ApiJournal.Outcome("jobs.get", "x", null, ErrorCode.FORBIDDEN, "no", null));
        }
        int before = written.size();
        for (int i = 0; i < 200; i++) {
            journal.agent(call("t1"), new ApiJournal.Outcome("builds.trigger", "team/app", null, ErrorCode.RATE_LIMITED,
                    "over budget", new JournalEntry.Sensitive(Map.of("ENV", "x"), null), true));
        }
        assertThat(written).hasSize(before + 200);
        assertThat(written.getLast().operation()).isEqualTo("builds.trigger");
    }

    @Test
    void trackedTokensAreBoundedAndEvictedWindowsAreFlushed() {
        List<JournalEntry> written = new ArrayList<>();
        ApiJournal journal = new ApiJournal(() -> written::add, () -> 0L);
        for (int i = 0; i < ApiJournal.AGENT_REFUSALS_PER_WINDOW + 3; i++) {
            journal.agent(call("first"), new ApiJournal.Outcome("jobs.get", "x", null, ErrorCode.FORBIDDEN, "no", null));
        }
        for (int i = 0; i < ApiJournal.MAX_TRACKED_KEYS; i++) {
            journal.agent(call("k" + i), new ApiJournal.Outcome("jobs.get", "x", null, ErrorCode.FORBIDDEN, "no", null));
        }
        assertThat(written).anySatisfy(e -> {
            assertThat(e.operation()).isEqualTo(ApiJournal.AGENT_SUMMARY_OPERATION);
            assertThat(e.source()).isEqualTo("agent:agent-first");
            assertThat(e.error()).startsWith("3 further");
        });
    }

    @Test
    void rawJobIsCut() {
        assertThat(ApiJournal.boundRaw(null)).isNull();
        assertThat(ApiJournal.boundRaw("a/b")).isEqualTo("a/b");
        assertThat(ApiJournal.boundRaw("x".repeat(5000))).hasSize(ApiJournal.MAX_RAW_JOB_CHARS);
    }

    // ------------------------------------------------------------------ A2: secret-hit limiter

    @Test
    void fiveSecretHitsPauseTheTokenForAnHourAndLockClearsIt() {
        AtomicLong now = new AtomicLong(1_000_000);
        SecretHitLimiter limiter = new SecretHitLimiter(now::get);
        for (int i = 0; i < SecretHitLimiter.MAX_HITS - 1; i++) {
            limiter.record("t1");
            now.addAndGet(1000);
        }
        limiter.check("t1"); // 4 hits: still allowed
        limiter.record("t1");
        assertThatThrownBy(() -> limiter.check("t1")).isInstanceOfSatisfying(GatewayException.class, e -> {
            assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(e.hint()).contains("Contact the administrator");
            assertThat(e.getMessage() + e.hint()).doesNotContainIgnoringCase("secret").doesNotContainIgnoringCase("token value");
        });
        limiter.check("t2"); // other tokens are unaffected
        now.addAndGet(SecretHitLimiter.WINDOW.toMillis() - 4000);
        limiter.check("t1"); // the oldest hit left the window
        limiter.record("t1");
        assertThatThrownBy(() -> limiter.check("t1")).isInstanceOf(GatewayException.class);
        limiter.onLock();
        limiter.check("t1");
    }

    // ------------------------------------------------------------------ A2/A6: screening handler errors

    private final FakeGateway fake = new FakeGateway();

    private SecretLeakDetector detector() {
        return SecretScanner.forEndpoint(fake.endpoint(), List.of());
    }

    private static ValidatedParams params(String op, Map<String, List<String>> query) {
        return ParamValidator.validateQuery(OperationCatalog.get(op), query);
    }

    @Test
    void handlerErrorsWithASecretBecomeTheGenericUpstreamError() {
        ValidatedParams p = params("jobs.get", Map.of("job", List.of("team/app")));
        String basic = Base64.getEncoder().encodeToString(
                (FakeGateway.JENKINS_USER + ":" + FakeGateway.JENKINS_TOKEN).getBytes(StandardCharsets.UTF_8));
        GatewayException generic = GatewayException.unexpectedUpstream(null);
        for (GatewayException leaking : List.of(
                new GatewayException(ErrorCode.INVALID_ARGUMENT, "bad value " + FakeGateway.JENKINS_TOKEN, null, null),
                new GatewayException(ErrorCode.INVALID_ARGUMENT, "bad", "parameters." + FakeGateway.JENKINS_TOKEN, null),
                new GatewayException(ErrorCode.NOT_FOUND, "x", null, "try " + FakeGateway.JENKINS_TOKEN),
                new GatewayException(ErrorCode.NOT_FOUND, "x", null, "Authorization: Basic " + basic))) {
            GatewayException screened = ApiPipeline.screen(leaking, detector(), p);
            assertThat(screened.code()).isEqualTo(generic.code());
            assertThat(screened.getMessage()).isEqualTo(generic.getMessage());
            assertThat(screened.hint()).isEqualTo(generic.hint());
            assertThat(screened.field()).isEqualTo(generic.field());
            assertThat(screened.secretWithheld()).isTrue();
            assertThat(screened.journalMessage()).isEqualTo(GatewayException.SECRET_WITHHELD_JOURNAL_TEXT);
        }
        GatewayException clean = new GatewayException(ErrorCode.NOT_FOUND, "No such build.", "build", null);
        assertThat(ApiPipeline.screen(clean, detector(), p)).isSameAs(clean);
    }

    @Test
    void anEchoOfTheAgentsOwnInputIsNotAnOracle() {
        // the agent sends a guess of the secret itself; an error echoing that guess must not tell whether it matched
        String guess = FakeGateway.JENKINS_TOKEN;
        ValidatedParams p = ParamValidator.validateJson(OperationCatalog.get("builds.trigger"),
                Map.of("job", "team/app", "parameters", Map.of("ENV", guess)));
        GatewayException echo = GatewayException.invalidArgument("parameters.ENV", "Value '" + guess + "' is not allowed.");
        assertThat(ApiPipeline.screen(echo, detector(), p)).isSameAs(echo);
        // but a secret that is not the agent's own input is still caught
        GatewayException other = GatewayException.invalidArgument("parameters.ENV", "Value 'x' is not allowed; "
                + FakeGateway.JENKINS_TOKEN.substring(1) + "!" + FakeGateway.JENKINS_TOKEN);
        ValidatedParams q = ParamValidator.validateJson(OperationCatalog.get("builds.trigger"),
                Map.of("job", "team/app", "parameters", Map.of("ENV", "short")));
        assertThat(ApiPipeline.screen(other, detector(), q).secretWithheld()).isTrue();
    }

    @Test
    void scannerHitIsIndistinguishableFromAnUnexpectedUpstreamResponse() {
        GatewayException hit = GatewayException.secretInResponse();
        GatewayException unexpected = GatewayException.unexpectedUpstream(new RuntimeException("boom"));
        assertThat(hit.code()).isEqualTo(unexpected.code());
        assertThat(hit.getMessage()).isEqualTo(unexpected.getMessage());
        assertThat(hit.hint()).isEqualTo(unexpected.hint()).isNull();
        assertThat(hit.field()).isEqualTo(unexpected.field());
        assertThat(hit.journalMessage()).isNotEqualTo(unexpected.journalMessage());
    }

    // ------------------------------------------------------------------ A7: vault lock after the POST was sent

    @Test
    void vaultLockAfterTheTriggerPostWasSentSaysItMayHaveBeenSent() {
        var trigger = OperationCatalog.get("builds.trigger");
        MutationTracker sent = new MutationTracker();
        sent.markSent();
        GatewayException after = ApiPipeline.afterMutation(trigger, sent, GatewayException.vaultLocked());
        assertThat(after.code()).isEqualTo(ErrorCode.VAULT_LOCKED);
        assertThat(after.hint()).contains("may already have been sent").contains("builds.list");
        assertThat(after.journalMessage()).contains("possibly sent").contains("trigger");

        GatewayException stop = ApiPipeline.afterMutation(OperationCatalog.get("builds.stop"), sent, GatewayException.vaultLocked());
        assertThat(stop.hint()).contains("builds.get");
        assertThat(stop.journalMessage()).contains("stop POST").contains("possibly sent");

        // not sent: unchanged
        GatewayException locked = GatewayException.vaultLocked();
        assertThat(ApiPipeline.afterMutation(trigger, new MutationTracker(), locked)).isSameAs(locked);
        // other codes after the POST: unchanged
        GatewayException timeout = new GatewayException(ErrorCode.TIMEOUT, null, null, null);
        assertThat(ApiPipeline.afterMutation(trigger, sent, timeout)).isSameAs(timeout);
    }

    // ------------------------------------------------------------------ C26: a draft stored before the call failed

    @Test
    void aBatchesDraftCallThatFailsAfterTheDraftWasStoredSaysSoSoThatARetryDoesNotStoreItTwice() {
        var draft = OperationCatalog.get("batches.draft");
        io.jgw.core.JournalNotes stored = new io.jgw.core.JournalNotes();
        stored.batch(42);

        GatewayException locked = ApiPipeline.afterDraftStored(draft, stored, GatewayException.vaultLocked());
        assertThat(locked.code()).isEqualTo(ErrorCode.VAULT_LOCKED);
        assertThat(locked.getMessage()).isEqualTo(GatewayException.vaultLocked().getMessage());
        assertThat(locked.hint()).contains("unlock").contains("already saved as batch #42").contains("batches.list");
        assertThat(locked.journalMessage()).contains("#42 was saved");

        GatewayException reRead = new GatewayException(ErrorCode.UPSTREAM_ERROR, "The batch storage failed.", null,
                "Retry later.");
        GatewayException after = ApiPipeline.afterDraftStored(draft, stored, reRead);
        assertThat(after.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        assertThat(after.getMessage()).isEqualTo("The batch storage failed.");
        assertThat(after.hint()).doesNotContain("unlock").contains("already saved as batch #42")
                .contains("before sending the draft again");

        // a withheld secret stays identical to every other withheld response (decision C16)
        GatewayException secret = GatewayException.secretInResponse();
        assertThat(ApiPipeline.afterDraftStored(draft, stored, secret)).isSameAs(secret);
        // nothing stored yet (a refusal before the insert saves nothing): unchanged
        GatewayException refused = GatewayException.invalidArgument("runs", "bad");
        assertThat(ApiPipeline.afterDraftStored(draft, new io.jgw.core.JournalNotes(), refused)).isSameAs(refused);
        // other operations: unchanged, also with a batch number in their notes
        assertThat(ApiPipeline.afterDraftStored(OperationCatalog.get("batches.create"), stored, refused))
                .isSameAs(refused);
    }
}
