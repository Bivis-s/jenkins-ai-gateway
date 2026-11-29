package io.jgw.web.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * The hourly budget of the batch operations (decision C20): a reservation takes all entries or none, uses the same
 * windows as {@code builds.trigger} and {@code builds.stop}, and gives back only what it still holds.
 */
class OperationLimiterHourlyBudgetTest {

    /** 3 triggers and 2 stops per hour. */
    private static final Limits LIMITS = new Limits(5, 30, 3, 2, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50);

    @Test
    void aReservationIsAllOrNothing() {
        OperationLimiter limiter = new OperationLimiter();
        HourlyBudget.Reservation two = limiter.reserve(HourlyBudget.Kind.TRIGGER, 2, LIMITS);
        assertThat(two.held()).isEqualTo(2);
        GatewayException refused = catchThrowableOfType(GatewayException.class,
                () -> limiter.reserve(HourlyBudget.Kind.TRIGGER, 2, LIMITS));
        assertThat(refused.code()).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(refused.getMessage()).contains("2 needed").contains("1 of 3 left");
        assertThat(limiter.hourlyUsage().triggers()).as("a refused reservation takes nothing").isEqualTo(2);
        assertThat(limiter.reserve(HourlyBudget.Kind.TRIGGER, 1, LIMITS).held()).isEqualTo(1);
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(3);
    }

    @Test
    void reservationsShareTheWindowsOfSingleTriggerAndStop() {
        OperationLimiter limiter = new OperationLimiter();
        limiter.reserve(HourlyBudget.Kind.STOP, 2, LIMITS);
        GatewayException stop = catchThrowableOfType(GatewayException.class,
                () -> limiter.acquire(OperationCatalog.get("builds.stop"), LIMITS));
        assertThat(stop.code()).isEqualTo(ErrorCode.RATE_LIMITED);
        // the trigger window is separate
        try (var permit = limiter.acquire(OperationCatalog.get("builds.trigger"), LIMITS)) {
            assertThat(permit).isNotNull();
        }
        GatewayException batch = catchThrowableOfType(GatewayException.class,
                () -> limiter.reserve(HourlyBudget.Kind.TRIGGER, 3, LIMITS));
        assertThat(batch.code()).isEqualTo(ErrorCode.RATE_LIMITED);
    }

    @Test
    void refundsGiveBackAtMostWhatIsHeld() {
        OperationLimiter limiter = new OperationLimiter();
        HourlyBudget.Reservation r = limiter.reserve(HourlyBudget.Kind.TRIGGER, 3, LIMITS);
        r.refund(1);
        assertThat(r.held()).isEqualTo(2);
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(2);
        r.refund(10);
        r.refund(-5);
        assertThat(r.held()).isZero();
        assertThat(limiter.hourlyUsage().triggers()).isZero();
        // a refund never removes entries of other calls
        HourlyBudget.Reservation other = limiter.reserve(HourlyBudget.Kind.TRIGGER, 1, LIMITS);
        r.refund(3);
        assertThat(other.held()).isEqualTo(1);
        assertThat(limiter.hourlyUsage().triggers()).isEqualTo(1);
    }

    @Test
    void entriesExpireAfterAnHourAndEmptyReservationsTakeNothing() {
        AtomicLong now = new AtomicLong(1_000_000);
        OperationLimiter limiter = new OperationLimiter(now::get);
        limiter.reserve(HourlyBudget.Kind.TRIGGER, 3, LIMITS);
        assertThat(catchThrowableOfType(GatewayException.class,
                () -> limiter.reserve(HourlyBudget.Kind.TRIGGER, 1, LIMITS)).code()).isEqualTo(ErrorCode.RATE_LIMITED);
        now.addAndGet(3_600_000);
        assertThat(limiter.reserve(HourlyBudget.Kind.TRIGGER, 3, LIMITS).held()).isEqualTo(3);
        assertThat(limiter.reserve(HourlyBudget.Kind.TRIGGER, 0, LIMITS)).isSameAs(HourlyBudget.EMPTY);
    }

    @Test
    void contextsWithoutABudgetRefuseEveryReservation() {
        assertThat(HourlyBudget.UNAVAILABLE.reserve(HourlyBudget.Kind.STOP, 0, LIMITS).held()).isZero();
        assertThat(catchThrowableOfType(GatewayException.class,
                () -> HourlyBudget.UNAVAILABLE.reserve(HourlyBudget.Kind.TRIGGER, 1, LIMITS)).code())
                .isEqualTo(ErrorCode.RATE_LIMITED);
    }
}
