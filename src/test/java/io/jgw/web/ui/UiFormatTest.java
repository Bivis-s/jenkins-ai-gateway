package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** The short creation time of the batches list: UTC, no seconds, the year only outside the current (UTC) year. */
class UiFormatTest {

    private static UiFormat at(String now) {
        return new UiFormat(Clock.fixed(Instant.parse(now), ZoneOffset.UTC));
    }

    @Test
    void shortTimeOmitsTheCurrentYearAndTheSeconds() {
        UiFormat fmt = at("2026-11-17T12:00:00Z");
        assertThat(fmt.shortTime(Instant.parse("2026-11-17T10:15:59.999Z"))).isEqualTo("17 Nov 10:15");
        assertThat(fmt.shortTime(Instant.parse("2026-01-01T00:00:00Z"))).isEqualTo("1 Jan 00:00");
        assertThat(fmt.shortTime(Instant.parse("2025-11-17T10:15:00Z"))).isEqualTo("17 Nov 2025 10:15");
        assertThat(fmt.shortTime(Instant.parse("2027-02-03T04:05:06Z"))).as("a future year is shown too")
                .isEqualTo("3 Feb 2027 04:05");
        assertThat(fmt.shortTime(null)).isEqualTo("-");
    }

    @Test
    void theYearBoundaryIsDecidedInUtc() {
        UiFormat newYear = at("2027-01-01T00:00:00Z");
        assertThat(newYear.shortTime(Instant.parse("2026-12-31T23:59:59Z"))).isEqualTo("31 Dec 2026 23:59");
        assertThat(newYear.shortTime(Instant.parse("2027-01-01T00:00:00Z"))).isEqualTo("1 Jan 00:00");

        UiFormat lastSecond = at("2026-12-31T23:59:59Z");
        assertThat(lastSecond.shortTime(Instant.parse("2026-12-31T23:59:59Z"))).isEqualTo("31 Dec 23:59");
        assertThat(lastSecond.shortTime(Instant.parse("2027-01-01T00:00:00Z"))).isEqualTo("1 Jan 2027 00:00");

        // a clock in another zone does not move the boundary: it is already 2027 in Tokyo, still 2026 in UTC
        UiFormat tokyo = new UiFormat(Clock.fixed(Instant.parse("2026-12-31T20:00:00Z"), ZoneId.of("Asia/Tokyo")));
        assertThat(tokyo.shortTime(Instant.parse("2026-12-31T10:00:00Z"))).isEqualTo("31 Dec 10:00");
    }

    @Test
    void isoTimeIsAWholeSecondUtcInstantForTheDatetimeAttribute() {
        UiFormat fmt = at("2026-11-17T12:00:00Z");
        assertThat(fmt.isoTime(Instant.parse("2026-11-17T10:15:07.890Z"))).isEqualTo("2026-11-17T10:15:07Z");
        assertThat(fmt.isoTime(null)).isNull();
        assertThat(fmt.time(Instant.parse("2026-11-17T10:15:07.890Z"))).isEqualTo("2026-11-17 10:15:07 UTC");
    }
}
