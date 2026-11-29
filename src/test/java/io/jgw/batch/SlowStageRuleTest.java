package io.jgw.batch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The "slower than usual" rule: more than twice the median and more than the median plus one minute. */
class SlowStageRuleTest {

    @Test
    void medianOfOddAndEvenCounts() {
        assertThat(SlowStageRule.median(List.of(30L, 10L, 20L))).isEqualTo(OptionalLong.of(20));
        assertThat(SlowStageRule.median(List.of(40L, 10L, 20L, 30L))).isEqualTo(OptionalLong.of(25));
        assertThat(SlowStageRule.median(List.of())).isEmpty();
        assertThat(SlowStageRule.median(null)).isEmpty();
    }

    @Test
    void bothConditionsMustHold() {
        // short stages: twice the median is not enough, the extra minute is needed too
        assertThat(SlowStageRule.isSlowAgainst(25_000, 10_000)).isFalse();
        assertThat(SlowStageRule.isSlowAgainst(70_000, 10_000)).isFalse();
        assertThat(SlowStageRule.isSlowAgainst(70_001, 10_000)).isTrue();
        // long stages: the minute is not enough, twice the median is needed too
        assertThat(SlowStageRule.isSlowAgainst(400_000, 300_000)).isFalse();
        assertThat(SlowStageRule.isSlowAgainst(600_000, 300_000)).isFalse();
        assertThat(SlowStageRule.isSlowAgainst(600_001, 300_000)).isTrue();
    }

    @Test
    void withoutHistoryNothingIsSlow() {
        assertThat(SlowStageRule.isSlow(10_000_000, List.of())).isFalse();
        assertThat(SlowStageRule.isSlow(10_000_000, null)).isFalse();
        assertThat(SlowStageRule.isSlowAgainst(10_000_000, 0)).isFalse();
        assertThat(SlowStageRule.isSlowAgainst(10_000_000, -1)).isFalse();
        assertThat(SlowStageRule.isSlow(200_000, List.of(30_000L, 30_000L, 40_000L))).isTrue();
    }
}
