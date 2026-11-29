package io.jgw.vault;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.AgentTokenVerifier;
import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.core.JournalKeyProvider;
import io.jgw.core.PolicyProvider;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.VaultLockListener;
import io.jgw.core.VaultState;
import io.jgw.core.VaultStateProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

/** The real Spring wiring: data dir from {@code gateway.data-dir}, production KDF, lazily resolved listeners. */
class VaultSpringWiringTest {

    @TempDir
    Path dir;

    static final List<String> EVENTS = new CopyOnWriteArrayList<>();

    static class Listener implements VaultLockListener {
        @Override
        public void onLock() {
            EVENTS.add("lock");
        }

        @Override
        public void onUnlock() {
            EVENTS.add("unlock");
        }
    }

    @Test
    void beansAreWiredAndListenersNotified() throws Exception {
        EVENTS.clear();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("gateway.data-dir", dir.toString())));
            ctx.register(VaultManager.class, VaultAdminService.class, VaultPolicyProvider.class,
                    VaultJenkinsEndpointProvider.class, Listener.class);
            ctx.refresh();

            assertThat(ctx.getBean(VaultStateProvider.class).state()).isEqualTo(VaultState.UNINITIALIZED);
            for (Class<?> port : List.of(PolicyProvider.class, JenkinsEndpointProvider.class, AgentTokenVerifier.class,
                    JournalKeyProvider.class, SecretLeakDetector.class)) {
                assertThat(ctx.getBeansOfType(port)).as(port.getSimpleName()).hasSize(1);
            }
            VaultAdminService admin = ctx.getBean(VaultAdminService.class);
            char[] code = Files.readString(dir.resolve("setup-code"), StandardCharsets.US_ASCII).strip().toCharArray();
            admin.setup(code, "production cost password".toCharArray(), true); // production Argon2id (64 MiB)
            assertThat(admin.status()).isEqualTo(VaultStatus.UNLOCKED);
            VaultFile.Parsed parsed = VaultFile.parse(Files.readAllBytes(dir.resolve("vault.bin")), KdfPolicy.PRODUCTION);
            assertThat(parsed.header().kdf()).isEqualTo(KdfPolicy.PRODUCTION.defaults());
            admin.lock();
            assertThat(EVENTS).containsExactly("unlock", "lock");
        }
        // context closed: directory lock released, a new instance can open it
        VaultManager again = VaultTestSupport.newManager(dir, new VaultTestSupport.MutableClock());
        again.close();
    }
}
