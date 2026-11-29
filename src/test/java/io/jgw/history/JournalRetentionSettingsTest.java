package io.jgw.history;

import static io.jgw.history.SqliteJournalTest.ids;
import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.GatewaySettings;
import io.jgw.core.JournalRetention;
import io.jgw.core.Limits;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Retention from the administrator's settings (decision E18): Forever deletes nothing by age, the other choices delete
 * by age, the size cap comes from the settings, the last settings seen stay in effect while the vault is locked, and
 * while the settings were never seen nothing is deleted by age and the largest cap applies.
 */
class JournalRetentionSettingsTest extends JournalTestSupport {

    /** The settings source; {@code null} = vault locked. */
    private final AtomicReference<GatewaySettings> settings = new AtomicReference<>();

    private SqliteJournal journal(GatewaySettings initial) {
        settings.set(initial);
        return journalWithSettings(() -> Optional.ofNullable(settings.get()));
    }

    private static GatewaySettings retention(JournalRetention r) {
        return GatewaySettings.defaults().withJournal(r, GatewaySettings.DEFAULT_JOURNAL_MAX_BYTES);
    }

    private void recordAged(SqliteJournal j) {
        j.record(entry(NOW.minus(Duration.ofDays(1000)), "d1000", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(366)), "d366", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(364)), "d364", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(91)), "d91", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(89)), "d89", "ui", "admin.unlock", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(31)), "d31", "ui", "builds.trigger", null, null, null));
        j.record(entry(NOW.minus(Duration.ofDays(29)), "d29", "ui", "jobs.list", null, null, null));
        j.record(entry(NOW, "now", "ui", "jobs.list", null, null, null));
        flush(j);
    }

    @Test
    void unknownSettingsDeleteNothingByAgeAndUseTheLargestCap() {
        SqliteJournal j = journal(null); // locked since start
        recordAged(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).hasSize(8);
        assertThat(j.retention().maxAge()).isNull();
        assertThat(j.retention().maxBytes()).isEqualTo(GatewaySettings.MAX_JOURNAL_MAX_BYTES);
        JournalUsage usage = j.usage();
        assertThat(usage.settingsKnown()).isFalse();
        assertThat(usage.retention()).isNull();
        assertThat(usage.maxBytes()).isEqualTo(10 * Limits.GIB);
        assertThat(usage.available()).isTrue();
        assertThat(usage.bytes()).isPositive();
    }

    @Test
    void foreverIsTheDefaultAndDeletesNothingByAge() {
        SqliteJournal j = journal(GatewaySettings.defaults());
        recordAged(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).hasSize(8);
        assertThat(j.usage().retention()).isEqualTo(JournalRetention.FOREVER);
        assertThat(j.usage().maxBytes()).isEqualTo(Limits.GIB);
        assertThat(j.lossStats().evicted()).isZero();
    }

    @Test
    void eachRetentionDeletesExactlyTheOlderRecordsAndDoesNotCountThemAsLost() {
        SqliteJournal j = journal(retention(JournalRetention.ONE_YEAR));
        recordAged(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now", "d29", "d31", "d89", "d91", "d364");

        settings.set(retention(JournalRetention.DAYS_90));
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now", "d29", "d31", "d89");

        settings.set(retention(JournalRetention.DAYS_30));
        assertThat(j.runRetention(WAIT)).isTrue();
        // age deletion treats important records (admin, trigger) like the others
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now", "d29");
        assertThat(j.lossStats().evicted()).as("deletion by age is the configured rule, not a loss").isZero();
    }

    @Test
    void theCapComesFromTheSettings() {
        long cap = 300 * Limits.MIB;
        SqliteJournal j = journal(GatewaySettings.defaults().withJournal(JournalRetention.FOREVER, cap));
        assertThat(j.retention().maxBytes()).isEqualTo(cap);
        assertThat(j.usage().maxBytes()).isEqualTo(cap);
        settings.set(GatewaySettings.defaults().withJournal(JournalRetention.FOREVER, GatewaySettings.MIN_JOURNAL_MAX_BYTES));
        assertThat(j.retention().maxBytes()).isEqualTo(100 * Limits.MIB);
    }

    @Test
    void theLastSettingsSeenStayInEffectWhileTheVaultIsLocked() {
        SqliteJournal j = journal(retention(JournalRetention.DAYS_30));
        assertThat(j.retention().maxAge()).isEqualTo(Duration.ofDays(30)); // seen once
        settings.set(null); // locked
        recordAged(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now", "d29");
        assertThat(j.usage().retention()).isEqualTo(JournalRetention.DAYS_30);
    }

    @Test
    void aSettingsSourceThatFailsIsTreatedAsLocked() {
        SqliteJournal j = journalWithSettings(() -> {
            throw new IllegalStateException("vault exploded");
        });
        recordAged(j);
        assertThat(j.runRetention(WAIT)).isTrue();
        assertThat(ids(j.search(null, 50, 0))).hasSize(8);
        assertThat(j.retention().maxBytes()).isEqualTo(GatewaySettings.MAX_JOURNAL_MAX_BYTES);
    }

    @Test
    void aSettingsChangeAndAnUnlockApplyTheRulesWithoutWaitingForTheHourlyCheck() {
        SqliteJournal j = journal(GatewaySettings.defaults());
        recordAged(j);
        assertThat(ids(j.search(null, 50, 0))).hasSize(8);

        settings.set(retention(JournalRetention.ONE_YEAR));
        j.retentionSettingsChanged();
        flush(j); // the retention task runs before the flush marker
        assertThat(ids(j.search(null, 50, 0))).hasSize(6);

        settings.set(retention(JournalRetention.DAYS_30));
        j.onLock(); // nothing happens on lock
        assertThat(ids(j.search(null, 50, 0))).hasSize(6);
        j.onUnlock();
        flush(j);
        assertThat(ids(j.search(null, 50, 0))).containsExactly("now", "d29");
    }

    @Test
    void retentionStartsAtOpeningWithTheSettingsOfThatMoment() {
        SqliteJournal j = journal(GatewaySettings.defaults());
        recordAged(j);
        stop(j);
        SqliteJournal again = journal(retention(JournalRetention.DAYS_90));
        flush(again);
        assertThat(ids(again.search(null, 50, 0))).containsExactly("now", "d29", "d31", "d89");
    }

    @Test
    void usageWarnsFromEightyPercentOfTheCap() {
        long cap = 1000;
        assertThat(new JournalUsage(true, 799, cap, JournalRetention.FOREVER).nearCap()).isFalse();
        assertThat(new JournalUsage(true, 800, cap, JournalRetention.FOREVER).nearCap()).isTrue();
        assertThat(new JournalUsage(true, 1200, cap, JournalRetention.FOREVER).nearCap()).isTrue();
        assertThat(new JournalUsage(true, 800, cap, JournalRetention.FOREVER).percent()).isEqualTo(80);
        assertThat(new JournalUsage(false, 0, cap, null).nearCap()).isFalse();
        assertThat(new JournalUsage(true, 10 * Limits.GIB, 10 * Limits.GIB, null).percent()).isEqualTo(100);
        assertThat(new JournalUsage(true, 1, 0, null).percent()).isZero();
    }
}
