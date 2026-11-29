package io.jgw.web.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.batch.DelayDefaults;
import io.jgw.batch.DelaySchedule;
import io.jgw.core.GatewayException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** The batch page's waiting texts (rounding) and the launch form's delay control (default state and validation). */
class DelayTextTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");

    @Test
    void waitsAreShownInWholeMinutesRoundedToTheNearestAndLessThanAMinuteBelowOne() {
        assertThat(DelayText.in(Duration.ZERO)).isEqualTo("in less than a minute");
        assertThat(DelayText.in(Duration.ofSeconds(-5))).isEqualTo("in less than a minute");
        assertThat(DelayText.in(Duration.ofSeconds(59))).isEqualTo("in less than a minute");
        assertThat(DelayText.in(Duration.ofSeconds(60))).isEqualTo("in ~1 min");
        assertThat(DelayText.in(Duration.ofSeconds(89))).isEqualTo("in ~1 min");
        assertThat(DelayText.in(Duration.ofSeconds(90))).isEqualTo("in ~2 min");
        assertThat(DelayText.in(Duration.ofSeconds(149))).isEqualTo("in ~2 min");
        assertThat(DelayText.in(Duration.ofMinutes(60))).isEqualTo("in ~60 min");
    }

    @Test
    void theNoteFollowsTheState() {
        DelaySchedule.Estimate scheduled = new DelaySchedule.Estimate(Map.of(2, NOW.plusSeconds(150)),
                DelaySchedule.State.SCHEDULED, NOW.plusSeconds(150));
        assertThat(DelayText.note(scheduled, NOW)).isEqualTo("Runs are sent one by one; next send in ~3 min.");
        assertThat(DelayText.note(new DelaySchedule.Estimate(Map.of(), DelaySchedule.State.BEHIND, NOW), NOW))
                .isEqualTo("Runs are sent one by one; the next run is due now.");
        assertThat(DelayText.note(new DelaySchedule.Estimate(Map.of(), DelaySchedule.State.OVERDUE, NOW), NOW))
                .contains("more than 30 minutes late and will not be sent");
        assertThat(DelayText.note(new DelaySchedule.Estimate(Map.of(), DelaySchedule.State.UNKNOWN, null), NOW))
                .isEqualTo("Runs are sent one by one.");
    }

    @Test
    void theFormOpensTickedFromTheThresholdOnOrWithTheDraftsDelay() {
        DelayDefaults d = new DelayDefaults(3, 45);
        assertThat(LaunchDelay.initial(2, d, null)).isEqualTo(new LaunchDelay(false, "45", d));
        assertThat(LaunchDelay.initial(3, d, null)).as("the threshold counts as at least").isEqualTo(new LaunchDelay(true, "45", d));
        assertThat(LaunchDelay.initial(4, d, null)).isEqualTo(new LaunchDelay(true, "45", d));
        assertThat(LaunchDelay.initial(1, d, 120)).as("the agent's delay, whatever the count")
                .isEqualTo(new LaunchDelay(true, "120", d));
    }

    @Test
    void onlyATickedBoxWithAWholeNumberInRangeGivesADelay() {
        DelayDefaults d = DelayDefaults.DEFAULT;
        assertThat(new LaunchDelay(false, "garbage", d).chosen()).isNull();
        assertThat(new LaunchDelay(false, null, d).chosen()).isNull();
        assertThat(new LaunchDelay(true, "1", d).chosen()).isEqualTo(1);
        assertThat(new LaunchDelay(true, " 3600 ", d).chosen()).isEqualTo(3600);
        for (String bad : new String[] {"0", "3601", "", " ", "abc", "1.5", "1,5", "-5", "+5", "1e2", "99999",
                "00000001", "٣"}) {
            assertThatThrownBy(() -> new LaunchDelay(true, bad, d).chosen()).as(bad)
                    .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.getMessage())
                            .contains("whole number of seconds from 1 to 3600"));
        }
        assertThatThrownBy(() -> new LaunchDelay(true, null, d).chosen()).as("ticked without a field")
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void thePostedStateIsReadAsSent() {
        DelayDefaults d = DelayDefaults.DEFAULT;
        MockHttpServletRequest none = new MockHttpServletRequest();
        assertThat(LaunchDelay.posted(none, d)).isEqualTo(new LaunchDelay(false, null, d));
        assertThat(LaunchDelay.posted(none, d).shown()).as("a field that was not posted shows the default").isEqualTo("60");
        MockHttpServletRequest ticked = new MockHttpServletRequest();
        ticked.addParameter("delay", "true");
        ticked.addParameter("delaySeconds", "x");
        assertThat(LaunchDelay.posted(ticked, d)).isEqualTo(new LaunchDelay(true, "x", d));
        MockHttpServletRequest other = new MockHttpServletRequest();
        other.addParameter("delay", "on");
        assertThat(LaunchDelay.posted(other, d).on()).as("only the form's own value ticks it").isFalse();
    }
}
