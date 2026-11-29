package io.jgw.vault;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.GatewaySettings;
import io.jgw.core.JenkinsEndpoint;
import io.jgw.core.JournalRetention;
import io.jgw.core.Limits;
import io.jgw.core.PolicySnapshot;
import io.jgw.vault.VaultContents.AgentTokenRecord;
import io.jgw.vault.VaultContents.JenkinsConfig;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * JSON encoding of the decrypted payload. Explicit DTOs, unknown fields rejected. The plaintext JSON only ever
 * exists in memory and is wiped by the caller after encryption/decryption.
 *
 * <p>Only <b>schema {@value #SCHEMA}</b> is read and written; every field is required. A payload of any other schema
 * (for example one written by a pre-release build) is refused with {@link UnsupportedSchemaException} before
 * anything else is decoded, which blocks the vault and leaves the file as it is (decisions E3, E21).
 */
final class PayloadCodec {

    static final int SCHEMA = 2;

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();
    /** Reads only the schema number; every other field is skipped, so no secret is materialized by this pass. */
    private static final JsonMapper SCHEMA_MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    /** The payload declares a schema this build does not read. */
    static final class UnsupportedSchemaException extends IllegalArgumentException {
        UnsupportedSchemaException() {
            super("unsupported payload schema");
        }
    }

    private record SchemaDto(Integer schema) {
    }

    record PayloadDto(int schema, long revision, JenkinsDto jenkins, List<String> enabledOperations,
                      List<RuleDto> rules, LimitsDto limits, List<TokenDto> agentTokens, byte[] journalKey,
                      byte[] batchKey, SettingsDto settings) {
    }

    record JenkinsDto(String url, String username, char[] apiToken, String caPem, boolean allowPlainHttp,
                      String tokenUpdatedAt, CheckDto lastCheck, String browserUrl) {
        @Override
        public String toString() {
            return "JenkinsDto[url=" + url + "]";
        }
    }

    record CheckDto(String checkedAt, boolean ok, String message) {
    }

    record RuleDto(String pattern, boolean read, boolean trigger, boolean stop,
                   Map<String, List<String>> parameterConstraints, String note) {
    }

    record LimitsDto(int connectTimeoutSeconds, int operationTimeoutSeconds, int triggersPerHour, int stopsPerHour,
                     int maxConcurrentOperations, int maxConcurrentDownloads, int logChunkBytes, long logScanBytes,
                     long artifactMaxBytes, int artifactDownloadTimeoutSeconds, int pageSize,
                     Integer maxBatchRuns, Integer draftsPerToken, Long archiveMaxBytes,
                     Integer archiveDownloadTimeoutSeconds) {
    }

    record SettingsDto(String journalRetention, Long journalMaxBytes, Integer launchConfirmWindowMinutes) {
    }

    record TokenDto(String id, String name, byte[] digest, String createdAt, String expiresAt, String lastUsedAt) {
    }

    private PayloadCodec() {
    }

    /** Serializes as schema {@value #SCHEMA}; the returned bytes contain secrets and must be wiped by the caller. */
    static byte[] encode(VaultContents c) {
        char[] token = null;
        try {
            JenkinsDto j = null;
            if (c.jenkins() != null) {
                JenkinsConfig jc = c.jenkins();
                JenkinsEndpoint e = jc.endpoint();
                token = e.apiTokenCopy();
                ConnectionCheck lc = jc.lastCheck();
                j = new JenkinsDto(e.baseUrl().toString(), e.username(), token, e.caPem().orElse(null),
                        e.allowPlainHttp(), jc.tokenUpdatedAt().toString(),
                        lc == null ? null : new CheckDto(lc.checkedAt().toString(), lc.ok(), lc.message()),
                        jc.browserUrl() == null ? null : jc.browserUrl().toString());
            }
            PolicySnapshot p = c.policy();
            List<RuleDto> rules = p.allowlist().rules().stream()
                    .map(r -> new RuleDto(r.pattern(), r.read(), r.trigger(), r.stop(), r.parameterConstraints(), r.note()))
                    .toList();
            Limits l = p.limits();
            LimitsDto ld = new LimitsDto(l.connectTimeoutSeconds(), l.operationTimeoutSeconds(), l.triggersPerHour(),
                    l.stopsPerHour(), l.maxConcurrentOperations(), l.maxConcurrentDownloads(), l.logChunkBytes(),
                    l.logScanBytes(), l.artifactMaxBytes(), l.artifactDownloadTimeoutSeconds(), l.pageSize(),
                    l.maxBatchRuns(), l.draftsPerToken(), l.archiveMaxBytes(), l.archiveDownloadTimeoutSeconds());
            List<TokenDto> tokens = c.tokens().stream()
                    .map(t -> new TokenDto(t.id(), t.name(), t.digest(), t.createdAt().toString(), str(t.expiresAt()),
                            str(t.lastUsedAt())))
                    .toList();
            GatewaySettings s = c.settings();
            SettingsDto sd = new SettingsDto(s.journalRetention().name(), s.journalMaxBytes(),
                    s.launchConfirmWindowMinutes());
            PayloadDto dto = new PayloadDto(SCHEMA, p.revision(), j, new ArrayList<>(p.enabledOperations()), rules, ld,
                    tokens, c.journalKey(), c.batchKey(), sd);
            return MAPPER.writeValueAsBytes(dto);
        } finally {
            VaultCrypto.wipe(token);
        }
    }

    /**
     * Parses and validates the payload (see the class comment).
     *
     * @throws UnsupportedSchemaException if the payload is not of schema {@value #SCHEMA}
     * @throws IllegalArgumentException   (or a Jackson / GatewayException runtime exception) if invalid
     */
    static VaultContents decode(byte[] json) {
        Integer schema = SCHEMA_MAPPER.readValue(json, SchemaDto.class).schema();
        if (schema == null || schema != SCHEMA) {
            throw new UnsupportedSchemaException();
        }
        PayloadDto d = MAPPER.readValue(json, PayloadDto.class);
        char[] token = d.jenkins() == null ? null : d.jenkins().apiToken();
        try {
            require(d.enabledOperations() != null && d.rules() != null && d.limits() != null
                    && d.agentTokens() != null && d.journalKey() != null, "missing payload field");
            require(d.journalKey().length == VaultCrypto.KEY_BYTES, "bad journal key");
            LimitsDto ld = d.limits();
            require(d.batchKey() != null && d.settings() != null && ld.maxBatchRuns() != null
                    && ld.draftsPerToken() != null && ld.archiveMaxBytes() != null
                    && ld.archiveDownloadTimeoutSeconds() != null, "missing payload field");
            require(d.batchKey().length == VaultCrypto.KEY_BYTES, "bad batch key");
            List<AllowRule> rules = new ArrayList<>();
            for (RuleDto r : d.rules()) {
                require(r != null, "null rule");
                rules.add(new AllowRule(r.pattern(), r.read(), r.trigger(), r.stop(),
                        r.parameterConstraints() == null ? Map.of() : r.parameterConstraints(), r.note()));
            }
            Limits limits = new Limits(ld.connectTimeoutSeconds(), ld.operationTimeoutSeconds(), ld.triggersPerHour(),
                    ld.stopsPerHour(), ld.maxConcurrentOperations(), ld.maxConcurrentDownloads(), ld.logChunkBytes(),
                    ld.logScanBytes(), ld.artifactMaxBytes(), ld.artifactDownloadTimeoutSeconds(), ld.pageSize(),
                    ld.maxBatchRuns(), ld.draftsPerToken(), ld.archiveMaxBytes(), ld.archiveDownloadTimeoutSeconds());
            Set<String> ops = new LinkedHashSet<>(d.enabledOperations());
            require(ops.size() == d.enabledOperations().size(), "duplicate operation id");
            PolicySnapshot policy = new PolicySnapshot(d.revision(), ops, Allowlist.of(rules), limits);

            List<AgentTokenRecord> tokens = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (TokenDto t : d.agentTokens()) {
                require(t != null && t.id() != null && ids.add(t.id()), "bad token record");
                tokens.add(new AgentTokenRecord(t.id(), t.name(), t.digest(), Instant.parse(t.createdAt()),
                        inst(t.expiresAt()), inst(t.lastUsedAt())));
            }

            JenkinsConfig jenkins = null;
            if (d.jenkins() != null) {
                JenkinsDto j = d.jenkins();
                require(j.url() != null && token != null, "bad jenkins record");
                URI browserUrl = j.browserUrl() == null ? null : JenkinsConfig.parseBrowserUrl(j.browserUrl());
                require(browserUrl == null || browserUrl.toString().equals(j.browserUrl()), "bad browser url");
                JenkinsEndpoint endpoint = new JenkinsEndpoint(URI.create(j.url()), j.username(), token, j.caPem(),
                        j.allowPlainHttp());
                CheckDto lc = j.lastCheck();
                jenkins = new JenkinsConfig(endpoint, Instant.parse(j.tokenUpdatedAt()),
                        lc == null ? null : new ConnectionCheck(Instant.parse(lc.checkedAt()), lc.ok(), lc.message()),
                        browserUrl);
            }
            SettingsDto sd = d.settings();
            require(sd.journalRetention() != null && sd.journalMaxBytes() != null
                    && sd.launchConfirmWindowMinutes() != null, "missing settings field");
            GatewaySettings settings = new GatewaySettings(JournalRetention.valueOf(sd.journalRetention()),
                    sd.journalMaxBytes(), sd.launchConfirmWindowMinutes());
            return new VaultContents(policy, jenkins, tokens, d.journalKey(), d.batchKey(), settings);
        } finally {
            VaultCrypto.wipe(token);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String str(Instant i) {
        return i == null ? null : i.toString();
    }

    private static Instant inst(String s) {
        return s == null ? null : Instant.parse(s);
    }
}
