package io.jgw.core;

import java.time.Duration;
import java.util.Optional;

/** How long journal entries are kept (administrator setting in the vault, {@link GatewaySettings}). */
public enum JournalRetention {
    FOREVER(null),
    ONE_YEAR(Duration.ofDays(365)),
    DAYS_90(Duration.ofDays(90)),
    DAYS_30(Duration.ofDays(30));

    private final Duration maxAge;

    JournalRetention(Duration maxAge) {
        this.maxAge = maxAge;
    }

    /** Maximum age of an entry; empty for {@link #FOREVER} (no deletion by age). */
    public Optional<Duration> maxAge() {
        return Optional.ofNullable(maxAge);
    }
}
