package io.jgw.core;

/**
 * The hourly trigger/stop budget of the agent API ({@link Limits#triggersPerHour()}, {@link Limits#stopsPerHour()};
 * gateway-wide, like the windows of {@code builds.trigger} and {@code builds.stop}), for operations that send more
 * than one POST (batches). Implemented by the web layer on those same windows.
 */
public interface HourlyBudget {

    /** Which hourly window to draw from. */
    enum Kind { TRIGGER, STOP }

    /**
     * Reserves {@code count} entries at once, or none: if fewer than {@code count} are left in the current hour,
     * nothing is reserved and {@link ErrorCode#RATE_LIMITED} is thrown.
     */
    Reservation reserve(Kind kind, int count, Limits limits);

    /** Entries reserved by {@link #reserve}; entries that were not used (no POST sent) are given back. */
    interface Reservation {

        /** Gives back up to {@code count} of the reserved entries; extra calls beyond the reserved total are ignored. */
        void refund(int count);

        /** Number of entries still held. */
        int held();
    }

    /** A reservation of nothing. */
    Reservation EMPTY = new Reservation() {
        @Override
        public void refund(int count) {
        }

        @Override
        public int held() {
            return 0;
        }
    };

    /** A budget that refuses every reservation (contexts without an agent token budget). */
    HourlyBudget UNAVAILABLE = (kind, count, limits) -> {
        if (count <= 0) {
            return EMPTY;
        }
        throw new GatewayException(ErrorCode.RATE_LIMITED, "No hourly budget is available for this call.", null,
                "Retry later.");
    };
}
