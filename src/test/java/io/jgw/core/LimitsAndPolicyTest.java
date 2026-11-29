package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LimitsAndPolicyTest {

    @Test
    void defaultsMatchSpec() {
        Limits l = Limits.defaults();
        assertThat(l.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(l.operationTimeout()).isEqualTo(Duration.ofSeconds(30));
        assertThat(l.triggersPerHour()).isEqualTo(20);
        assertThat(l.stopsPerHour()).isEqualTo(10);
        assertThat(l.maxConcurrentOperations()).isEqualTo(4);
        assertThat(l.maxConcurrentDownloads()).isEqualTo(2);
        assertThat(l.logChunkBytes()).isEqualTo(64 * 1024);
        assertThat(l.logScanBytes()).isEqualTo(20L * 1024 * 1024);
        assertThat(l.artifactMaxBytes()).isEqualTo(2L * 1024 * 1024 * 1024);
        assertThat(l.maxBatchRuns()).isEqualTo(15);
        assertThat(l.draftsPerToken()).isEqualTo(20);
        assertThat(l.archiveMaxBytes()).isEqualTo(2L * 1024 * 1024 * 1024);
        assertThat(l.archiveDownloadTimeout()).isEqualTo(Duration.ofMinutes(30));
        assertThat(l.artifactDownloadTimeout()).isEqualTo(Duration.ofMinutes(10));
        assertThat(l.pageSize()).isEqualTo(50);
        assertThat(Limits.JSON_BODY_MAX_BYTES).isEqualTo(64 * 1024);
        assertThat(Limits.JSON_MAX_DEPTH).isEqualTo(16);
    }

    @Test
    void maximaAreAcceptedAndExceedingIsRejected() {
        Limits max = new Limits(60, 120, 200, 100, 16, 4, 1024 * 1024, 200L * 1024 * 1024, 4L * 1024 * 1024 * 1024,
                3600, 500);
        assertThat(max.pageSize()).isEqualTo(500);
        assertThatThrownBy(() -> new Limits(61, 30, 20, 10, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("connectTimeoutSeconds"));
        assertThatThrownBy(() -> new Limits(5, 121, 20, 10, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 201, 10, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 101, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 17, 2, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 4, 5, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 4, 2, (1 << 20) + 1, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 4, 2, 65536, (200L << 20) + 1, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 4, 2, 65536, 20L << 20, (4L << 30) + 1, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 4, 2, 65536, 20L << 20, 500L << 20, 3601, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 4, 2, 65536, 20L << 20, 500L << 20, 600, 501))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(0, 30, 20, 10, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOf(GatewayException.class);
        assertThatThrownBy(() -> new Limits(5, 30, 20, 10, 2, 3, 65536, 20L << 20, 500L << 20, 600, 50))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("maxConcurrentDownloads"));
    }

    @Test
    void clampsPageSize() {
        Limits l = Limits.defaults();
        assertThat(l.clampPageSize(500)).isEqualTo(50);
        assertThat(l.clampPageSize(0)).isEqualTo(1);
        assertThat(l.clampPageSize(7)).isEqualTo(7);
    }

    @Test
    void initialPolicyHasEverythingDisabled() {
        PolicySnapshot p = PolicySnapshot.initial();
        assertThat(p.enabledOperations()).isEmpty();
        assertThat(p.allowlist().rules()).isEmpty();
        assertThat(p.limits()).isEqualTo(Limits.defaults());
        assertThatThrownBy(() -> p.requireEnabled("builds.stop"))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN);
                    assertThat(e.hint()).contains("builds.stop");
                });
    }

    @Test
    void snapshotRejectsUnknownOperations() {
        assertThatThrownBy(() -> new PolicySnapshot(1, Set.of("jobs.delete"), Allowlist.empty(), Limits.defaults()))
                .isInstanceOf(GatewayException.class);
        PolicySnapshot p = new PolicySnapshot(3, Set.of("jobs.list"), Allowlist.empty(), Limits.defaults());
        assertThat(p.isEnabled("jobs.list")).isTrue();
        assertThat(p.isEnabled("jobs.get")).isFalse();
    }

    @Test
    void errorCodesMatchSpecStatuses() {
        assertThat(ErrorCode.VAULT_LOCKED.httpStatus()).isEqualTo(423);
        assertThat(ErrorCode.UNAUTHORIZED.httpStatus()).isEqualTo(401);
        assertThat(ErrorCode.FORBIDDEN.httpStatus()).isEqualTo(403);
        assertThat(ErrorCode.INVALID_ARGUMENT.httpStatus()).isEqualTo(400);
        assertThat(ErrorCode.NOT_FOUND.httpStatus()).isEqualTo(404);
        assertThat(ErrorCode.UNSUPPORTED_OBJECT.httpStatus()).isEqualTo(422);
        assertThat(ErrorCode.LIMIT_EXCEEDED.httpStatus()).isEqualTo(413);
        assertThat(ErrorCode.RATE_LIMITED.httpStatus()).isEqualTo(429);
        assertThat(ErrorCode.UPSTREAM_AUTH.httpStatus()).isEqualTo(502);
        assertThat(ErrorCode.UPSTREAM_ERROR.httpStatus()).isEqualTo(502);
        assertThat(ErrorCode.TIMEOUT.httpStatus()).isEqualTo(504);
        assertThat(ErrorCode.AMBIGUOUS.httpStatus()).isEqualTo(409); // decision C19 (user request)
        assertThat(ErrorCode.PARAMETERS_CHANGED.httpStatus()).isEqualTo(409); // decision C21 (user request)
        assertThat(ErrorCode.values()).hasSize(13);
    }
}
