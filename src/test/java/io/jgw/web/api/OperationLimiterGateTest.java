package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The admin UI's Jenkins reads share the agent's concurrency counters (decision H1). */
class OperationLimiterGateTest {

    /** Two concurrent operations, one download. */
    private static final Limits LIMITS = new Limits(5, 30, 2, 1, 2, 1, 65536, 20L << 20, 500L << 20, 600, 50);

    @Test
    void uiSlotsAndAgentCallsUseTheSameCounter() {
        OperationLimiter limiter = new OperationLimiter();
        ConcurrencyGate gate = limiter;
        var read = OperationCatalog.get("jobs.get");
        try (var agent = limiter.acquire(read, LIMITS); var ui = gate.acquire(false, LIMITS, Duration.ZERO)) {
            assertThat(agent).isNotNull();
            assertThat(ui).isNotNull();
            // full: neither the agent nor the UI gets a third slot
            GatewayException agentRefused = catchThrowableOfType(GatewayException.class, () -> limiter.acquire(read, LIMITS));
            assertThat(agentRefused.code()).isEqualTo(ErrorCode.RATE_LIMITED);
            GatewayException uiRefused = catchThrowableOfType(GatewayException.class,
                    () -> gate.acquire(false, LIMITS, Duration.ofMillis(50)));
            assertThat(uiRefused.code()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(uiRefused.getMessage()).contains("limit 2");
        }
        // both released
        try (var a = gate.acquire(false, LIMITS, Duration.ZERO); var b = gate.acquire(false, LIMITS, Duration.ZERO)) {
            assertThat(a).isNotNull();
            assertThat(b).isNotNull();
        }
    }

    @Test
    void aWaitingSlotIsGrantedWhenAnotherIsReleased() throws Exception {
        OperationLimiter limiter = new OperationLimiter();
        var first = limiter.acquire(OperationCatalog.get("jobs.get"), LIMITS);
        var second = limiter.acquire(false, LIMITS, Duration.ZERO);
        CompletableFuture<ConcurrencyGate.Slot> waiting = CompletableFuture.supplyAsync(
                () -> limiter.acquire(false, LIMITS, Duration.ofSeconds(10)));
        Thread.sleep(150);
        assertThat(waiting).isNotDone();
        first.close();
        ConcurrencyGate.Slot granted = waiting.get(5, TimeUnit.SECONDS);
        assertThat(granted).isNotNull();
        granted.close();
        second.close();
    }

    @Test
    void aDownloadSlotNeedsAFreeDownloadSlot() {
        OperationLimiter limiter = new OperationLimiter();
        try (var agentDownload = limiter.acquire(OperationCatalog.get("artifacts.download"), LIMITS)) {
            assertThat(agentDownload).isNotNull();
            GatewayException e = catchThrowableOfType(GatewayException.class,
                    () -> limiter.acquire(true, LIMITS, Duration.ofMillis(20)));
            assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED);
            assertThat(e.getMessage()).contains("downloads");
            // a plain read still fits
            limiter.acquire(false, LIMITS, Duration.ZERO).close();
        }
    }

    @Test
    void closingASlotTwiceReleasesItOnce() {
        OperationLimiter limiter = new OperationLimiter();
        var a = limiter.acquire(false, LIMITS, Duration.ZERO);
        var b = limiter.acquire(false, LIMITS, Duration.ZERO);
        a.close();
        a.close();
        var c = limiter.acquire(false, LIMITS, Duration.ZERO);
        assertThat(catchThrowableOfType(GatewayException.class, () -> limiter.acquire(false, LIMITS, Duration.ZERO))
                .code()).isEqualTo(ErrorCode.RATE_LIMITED);
        b.close();
        c.close();
    }
}
