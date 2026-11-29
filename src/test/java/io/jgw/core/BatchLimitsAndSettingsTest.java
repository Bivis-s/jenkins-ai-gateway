package io.jgw.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Bounds of the batch limits and of the vault-stored administrator settings (decision E19). */
class BatchLimitsAndSettingsTest {

    private static Limits batch(int runs, int drafts, long archiveBytes, int archiveSeconds) {
        Limits d = Limits.defaults();
        return new Limits(d.connectTimeoutSeconds(), d.operationTimeoutSeconds(), d.triggersPerHour(),
                d.stopsPerHour(), d.maxConcurrentOperations(), d.maxConcurrentDownloads(), d.logChunkBytes(),
                d.logScanBytes(), d.artifactMaxBytes(), d.artifactDownloadTimeoutSeconds(), d.pageSize(), runs, drafts,
                archiveBytes, archiveSeconds);
    }

    @Test
    void elevenArgumentConstructorFillsTheBatchDefaults() {
        Limits l = new Limits(5, 30, 20, 10, 4, 2, 65536, 20L << 20, 500L << 20, 600, 50);
        assertThat(l.artifactMaxBytes()).isEqualTo(500L << 20);
        assertThat(l.maxBatchRuns()).isEqualTo(Limits.DEFAULT_MAX_BATCH_RUNS);
        assertThat(l.draftsPerToken()).isEqualTo(Limits.DEFAULT_DRAFTS_PER_TOKEN);
        assertThat(l.archiveMaxBytes()).isEqualTo(Limits.DEFAULT_ARCHIVE_MAX_BYTES);
        assertThat(l.archiveDownloadTimeoutSeconds()).isEqualTo(Limits.DEFAULT_ARCHIVE_DOWNLOAD_TIMEOUT_SECONDS);
    }

    @Test
    void batchLimitBoundsAreInclusive() {
        Limits min = batch(1, 1, Limits.MIB, 60);
        assertThat(min.archiveDownloadTimeout()).isEqualTo(Duration.ofMinutes(1));
        Limits max = batch(50, 100, 16 * Limits.GIB, 7200);
        assertThat(max.archiveDownloadTimeout()).isEqualTo(Duration.ofHours(2));
        assertThat(Limits.defaults().artifactMaxBytes()).isEqualTo(2 * Limits.GIB);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "maxBatchRuns, 0, 20, 1048576, 1800",
            "maxBatchRuns, 51, 20, 1048576, 1800",
            "draftsPerToken, 15, 0, 1048576, 1800",
            "draftsPerToken, 15, 101, 1048576, 1800",
            "archiveMaxBytes, 15, 20, 1048575, 1800",
            "archiveMaxBytes, 15, 20, 17179869185, 1800",
            "archiveDownloadTimeoutSeconds, 15, 20, 1048576, 59",
            "archiveDownloadTimeoutSeconds, 15, 20, 1048576, 7201",
    })
    void batchLimitsOutOfBoundsAreRejectedWithTheirField(String field, int runs, int drafts, long bytes, int seconds) {
        assertThatThrownBy(() -> batch(runs, drafts, bytes, seconds))
                .isInstanceOfSatisfying(GatewayException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_ARGUMENT);
                    assertThat(e.field()).isEqualTo(field);
                });
    }

    @Test
    void settingsDefaultsAndBounds() {
        GatewaySettings d = GatewaySettings.defaults();
        assertThat(d.journalRetention()).isEqualTo(JournalRetention.FOREVER);
        assertThat(d.journalMaxBytes()).isEqualTo(Limits.GIB);
        assertThat(d.launchConfirmWindowMinutes()).isEqualTo(10);

        assertThat(new GatewaySettings(JournalRetention.DAYS_30, 100L * Limits.MIB, 0).launchConfirmWindowMinutes())
                .isZero();
        assertThat(new GatewaySettings(JournalRetention.ONE_YEAR, 10 * Limits.GIB, 30).journalMaxBytes())
                .isEqualTo(10 * Limits.GIB);
        assertThatThrownBy(() -> new GatewaySettings(JournalRetention.FOREVER, 100L * Limits.MIB - 1, 10))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("journalMaxBytes"));
        assertThatThrownBy(() -> new GatewaySettings(JournalRetention.FOREVER, 10 * Limits.GIB + 1, 10))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("journalMaxBytes"));
        assertThatThrownBy(() -> new GatewaySettings(JournalRetention.FOREVER, Limits.GIB, -1))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.field()).isEqualTo("launchConfirmWindowMinutes"));
        assertThatThrownBy(() -> new GatewaySettings(JournalRetention.FOREVER, Limits.GIB, 31))
                .isInstanceOfSatisfying(GatewayException.class,
                        e -> assertThat(e.field()).isEqualTo("launchConfirmWindowMinutes"));
        assertThatThrownBy(() -> new GatewaySettings(null, Limits.GIB, 10))
                .isInstanceOfSatisfying(GatewayException.class, e -> assertThat(e.field()).isEqualTo("journalRetention"));
    }

    @Test
    void retentionAges() {
        assertThat(JournalRetention.FOREVER.maxAge()).isEmpty();
        assertThat(JournalRetention.ONE_YEAR.maxAge()).contains(Duration.ofDays(365));
        assertThat(JournalRetention.DAYS_90.maxAge()).contains(Duration.ofDays(90));
        assertThat(JournalRetention.DAYS_30.maxAge()).contains(Duration.ofDays(30));
    }

    @Test
    void paramKindsAndDefinitions() {
        assertThat(ParamKind.STRING.supported()).isTrue();
        assertThat(ParamKind.CHOICE.supported()).isTrue();
        assertThat(ParamKind.PASSWORD.supported()).isFalse();
        assertThat(ParamKind.FILE.supported()).isFalse();
        for (ParamKind k : ParamKind.values()) {
            assertThat(ParamKind.ofLabel(k.label())).isEqualTo(k);
        }
        assertThatThrownBy(() -> ParamKind.ofLabel("STRING")).isInstanceOf(IllegalArgumentException.class);
        ParamDefinition d = new ParamDefinition("N", ParamKind.TEXT, null, null, "x".repeat(2500));
        assertThat(d.description()).hasSize(ParamDefinition.MAX_DESCRIPTION_LENGTH);
        assertThat(d.choices()).isEmpty();
        assertThatThrownBy(() -> new ParamDefinition("", ParamKind.TEXT, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(JobKind.FOLDER.isContainer()).isTrue();
        assertThat(JobKind.MULTIBRANCH.isContainer()).isTrue();
        assertThat(JobKind.PIPELINE.isContainer()).isFalse();
    }
}
