package io.jgw.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.jgw.batch.BatchStore;
import io.jgw.core.BatchKeyProvider;
import io.jgw.core.GatewaySettingsProvider;
import io.jgw.core.JournalKeyProvider;
import io.jgw.core.VaultLockListener;
import io.jgw.history.SqliteJournal;
import io.jgw.vault.VaultManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * {@code gateway.public-base-url}: loopback http origin only, normalized, fail fast otherwise. {@code gateway.data-dir}:
 * any relative path (also one starting with {@code ..}, as documented for development) binds, and its readers resolve
 * it against the working directory.
 */
class GatewayPropertiesTest {

    private static GatewayProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values)).bindOrCreate("gateway", GatewayProperties.class);
    }

    @Test
    void defaultIsTheDocumentedOrigin() {
        GatewayProperties p = bind(Map.of());
        assertThat(p.publicBaseUrl()).isEqualTo("http://127.0.0.1:8090");
        assertThat(p.apiBaseUrl()).isEqualTo("http://127.0.0.1:8090/api/v1");
        assertThat(bind(Map.of("gateway.public-base-url", " ")).publicBaseUrl()).isEqualTo("http://127.0.0.1:8090");
    }

    @Test
    void loopbackOriginsAreAcceptedAndNormalized() {
        assertThat(GatewayProperties.normalizePublicBaseUrl("http://localhost:8090")).isEqualTo("http://localhost:8090");
        assertThat(GatewayProperties.normalizePublicBaseUrl("HTTP://LocalHost:8090/")).isEqualTo("http://localhost:8090");
        assertThat(GatewayProperties.normalizePublicBaseUrl("http://[::1]:9000")).isEqualTo("http://[::1]:9000");
        assertThat(GatewayProperties.normalizePublicBaseUrl("http://127.0.0.1")).isEqualTo("http://127.0.0.1");
        assertThat(bind(Map.of("gateway.public-base-url", "http://localhost:8091")).apiBaseUrl())
                .isEqualTo("http://localhost:8091/api/v1");
    }

    @Test
    void aRelativeDataDirectoryStartingWithDotDotBinds() {
        // as a Path, Spring read the value as a resource location and refused it: the application did not start
        assertThat(bind(Map.of("gateway.data-dir", "../jenkins-gateway-dev-data")).dataDir())
                .isEqualTo("../jenkins-gateway-dev-data");
        assertThat(bind(Map.of("gateway.data-dir", "/data")).dataDir()).isEqualTo("/data");
        assertThat(bind(Map.of()).dataDir()).as("the default of every reader").isEqualTo("./data");
    }

    /**
     * The vault, the journal and the batch store read {@code gateway.data-dir} themselves (with the same
     * {@code ./data} default); each resolves a relative value, also one with {@code ..}, against the working
     * directory. Created below {@code build/tmp} of the working directory and removed afterwards.
     */
    @Test
    void everyReaderResolvesARelativeDataDirectoryAgainstTheWorkingDirectory() throws Exception {
        String unique = "jgw-data-dir-" + UUID.randomUUID();
        String relative = "build/tmp/" + unique + "/unused/../data";
        Path expected = Path.of("").toAbsolutePath().resolve("build/tmp").resolve(unique).resolve("data");
        StaticListableBeanFactory none = new StaticListableBeanFactory();
        VaultManager vault = new VaultManager(relative, none.getBeanProvider(VaultLockListener.class));
        SqliteJournal journal = new SqliteJournal(relative, none.getBeanProvider(JournalKeyProvider.class),
                none.getBeanProvider(GatewaySettingsProvider.class));
        BatchStore batches = new BatchStore(relative, none.getBeanProvider(BatchKeyProvider.class));
        try {
            assertThat(vault.setupCodeFile()).isEqualTo(expected.resolve("setup-code")).exists();
            assertThat(expected.resolve("batches.db")).exists();
            Instant until = Instant.now().plusSeconds(10); // the journal opens its file in the background
            while (!Files.exists(expected.resolve("journal.db")) && Instant.now().isBefore(until)) {
                Thread.sleep(20);
            }
            assertThat(expected.resolve("journal.db")).exists();
            try (Stream<Path> files = Files.list(expected.getParent())) {
                assertThat(files.map(f -> f.getFileName().toString())).containsExactlyInAnyOrder("data");
            }
        } finally {
            batches.close();
            journal.close();
            vault.close();
            deleteRecursively(expected.getParent());
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path p : all.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://127.0.0.1:8090", "ftp://127.0.0.1:8090", "127.0.0.1:8090", "//127.0.0.1:8090",
            "http://example.com:8090", "http://10.0.0.5:8090", "http://0.0.0.0:8090", "http://127.0.0.2:8090",
            "http://localhost.evil.com:8090", "http://user:pw@127.0.0.1:8090", "http://127.0.0.1:8090/api/v1",
            "http://127.0.0.1:8090/x", "http://127.0.0.1:8090?x=1", "http://127.0.0.1:8090#f", "http://127.0.0.1:0",
            "http://127.0.0.1:99999", "http:/127.0.0.1", "http://", "not a url", "mailto:a@127.0.0.1"})
    void everythingElseFailsFast(String value) {
        assertThatThrownBy(() -> GatewayProperties.normalizePublicBaseUrl(value))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GATEWAY_PUBLIC_BASE_URL");
        // Spring binding (startup) fails as well
        assertThatThrownBy(() -> bind(Map.of("gateway.public-base-url", value))).isInstanceOf(BindException.class);
    }
}
