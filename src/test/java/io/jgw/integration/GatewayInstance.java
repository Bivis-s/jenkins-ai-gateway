package io.jgw.integration;

import io.jgw.GatewayApplication;
import io.jgw.core.AllowRule;
import io.jgw.core.Limits;
import io.jgw.core.OperationCatalog;
import io.jgw.vault.CreatedAgentToken;
import io.jgw.vault.JenkinsConnectionUpdate;
import io.jgw.vault.VaultAdminService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The real gateway application (embedded Tomcat on a free loopback port, own data directory) started in this JVM.
 * It is configured exclusively through {@link VaultAdminService}, the same service the admin UI uses; agents talk
 * to it only over HTTP ({@link AgentClient}).
 *
 * <p>The port is chosen up front (not {@code server.port=0}) because the Host filter needs the exact
 * {@code host:port} in {@code gateway.allowed-hosts} before the server starts.
 */
final class GatewayInstance implements AutoCloseable {

    final Path dataDir;
    final int port;
    final ConfigurableApplicationContext context;
    final VaultAdminService admin;

    private GatewayInstance(Path dataDir, int port, ConfigurableApplicationContext context) {
        this.dataDir = dataDir;
        this.port = port;
        this.context = context;
        this.admin = context.getBean(VaultAdminService.class);
    }

    static Path newDataDir() {
        try {
            return Files.createTempDirectory("jgw-it-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Starts the application on {@code dataDir} (a fresh one creates a setup code; an initialized one is locked). */
    static GatewayInstance start(Path dataDir) {
        int port = freePort();
        // command-line arguments: they take precedence over application.yaml (default properties would not)
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("server.address", "127.0.0.1");
        props.put("server.port", port);
        props.put("gateway.allowed-hosts", "127.0.0.1:" + port);
        props.put("gateway.data-dir", dataDir.toString());
        String[] args = props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(GatewayApplication.class).run(args);
        return new GatewayInstance(dataDir, port, ctx);
    }

    /** A fresh gateway: setup with the code from the data directory, leaving the vault unlocked and empty. */
    static GatewayInstance startFresh() {
        GatewayInstance g = start(newDataDir());
        g.setup();
        return g;
    }

    String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    <T> T bean(Class<T> type) {
        return context.getBean(type);
    }

    void setup() {
        try {
            String code = Files.readString(admin.setupCodeFile()).strip();
            admin.setup(code.toCharArray(), pw(), true);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static char[] pw() {
        return ItEnv.MASTER_PASSWORD.toCharArray();
    }

    long rev() {
        return admin.view().revision();
    }

    void unlock() {
        admin.unlock(pw());
    }

    void lock() {
        admin.lock();
    }

    void jenkins(String url, String user, String token) {
        admin.updateJenkinsConnection(pw(), rev(),
                new JenkinsConnectionUpdate(url, user, token == null ? null : token.toCharArray(), null, url.startsWith("http:")));
    }

    void jenkins() {
        jenkins(ItEnv.JENKINS_URL, ItEnv.JENKINS_USER, ItEnv.JENKINS_TOKEN);
    }

    void enableAllOperations() {
        admin.enableAllReadOperations(pw(), rev());
        for (String id : OperationCatalog.ids()) {
            enable(id, true);
        }
    }

    void enable(String operationId, boolean enabled) {
        admin.setOperationEnabled(pw(), rev(), operationId, enabled);
    }

    void rules(AllowRule... rules) {
        admin.replaceRules(pw(), rev(), List.of(rules));
    }

    void limits(Limits limits) {
        admin.updateLimits(pw(), rev(), limits);
    }

    CreatedAgentToken token(String name) {
        return admin.createAgentToken(pw(), rev(), name, null, true);
    }

    void revoke(String tokenId) {
        admin.revokeAgentToken(pw(), rev(), tokenId);
    }

    @Override
    public void close() {
        context.close();
    }

    /** Best-effort recursive delete (sqlite may keep a handle a moment longer on Windows). */
    static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // left for the OS temp cleanup
                }
            });
        } catch (IOException ignored) {
            // ignore
        }
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
