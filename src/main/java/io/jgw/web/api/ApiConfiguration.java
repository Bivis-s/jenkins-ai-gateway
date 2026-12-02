package io.jgw.web.api;

import io.jgw.batch.BatchStore;
import io.jgw.batch.DelayDefaults;
import io.jgw.core.AgentTokenVerifier;
import io.jgw.core.JenkinsEndpointProvider;
import io.jgw.core.JournalRecorder;
import io.jgw.core.OperationHandler;
import io.jgw.core.PolicyProvider;
import io.jgw.core.SecretLeakDetector;
import io.jgw.core.VaultStateProvider;
import io.jgw.history.JournalQueryService;
import io.jgw.web.GatewayProperties;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;

/**
 * Wiring of the agent API. The ports implemented by other packages ({@code vault}, {@code jenkins},
 * {@code history}) are injected lazily through {@link ObjectProvider}s and resolved per call, so the application
 * starts while some of them are still missing: then every API call fails safely ({@code VAULT_LOCKED} without a
 * vault, {@code UPSTREAM_ERROR} for an operation without handler) and journaling is a no-op.
 */
@Configuration(proxyBeanMethods = false)
public class ApiConfiguration {

    @Bean
    ApiResponseWriter apiResponseWriter() {
        return new ApiResponseWriter();
    }

    @Bean
    StrictJsonReader apiStrictJsonReader() {
        return new StrictJsonReader();
    }

    @Bean
    FailedAuthLimiter apiFailedAuthLimiter() {
        return new FailedAuthLimiter();
    }

    @Bean
    OperationLimiter apiOperationLimiter() {
        return new OperationLimiter();
    }

    /** Secret-scanner hit limiter per agent token; a {@code VaultLockListener}, so it is cleared on lock. */
    @Bean
    SecretHitLimiter apiSecretHitLimiter() {
        return new SecretHitLimiter();
    }

    @Bean
    InFlightRegistry apiInFlightRegistry() {
        return new InFlightRegistry();
    }

    /**
     * Fallback until {@code history} provides the real recorder. {@code @Fallback}: should both get registered
     * (configuration order between packages is not guaranteed), direct injection still picks the real one.
     */
    @Bean
    @Fallback
    @ConditionalOnMissingBean(JournalRecorder.class)
    NoopJournalRecorder noopJournalRecorder() {
        return new NoopJournalRecorder();
    }

    @Bean
    ApiJournal apiJournal(ObjectProvider<JournalRecorder> recorders, ObjectProvider<JournalSecrets> secrets) {
        ApiJournal journal = new ApiJournal(new RecorderSupplier(recorders));
        secrets.ifAvailable(s -> journal.redactWith(s::redact));
        return journal;
    }

    @Bean
    ApiAuthenticator apiAuthenticator(ObjectProvider<VaultStateProvider> vaultState,
                                      ObjectProvider<AgentTokenVerifier> verifier, FailedAuthLimiter limiter,
                                      ApiJournal journal, ApiResponseWriter writer) {
        return new ApiAuthenticator(vaultState::getIfAvailable, verifier::getIfAvailable, limiter, journal, writer);
    }

    @Bean
    OperationHandlers apiOperationHandlers(ObjectProvider<OperationHandler> handlers) {
        return new OperationHandlers(handlers.orderedStream().toList());
    }

    @Bean
    ApiPipeline apiPipeline(ObjectProvider<VaultStateProvider> vaultState, ObjectProvider<PolicyProvider> policy,
                            ObjectProvider<JenkinsEndpointProvider> endpoints,
                            ObjectProvider<SecretLeakDetector> leakDetector, OperationHandlers handlers,
                            OperationLimiter limiter, InFlightRegistry inFlight, StrictJsonReader json,
                            ApiResponseWriter writer, ApiJournal journal, GatewayProperties properties,
                            SecretHitLimiter secretHits, ObjectProvider<JournalQueryService> journalQueries,
                            ObjectProvider<BatchStore> batches) {
        return new ApiPipeline(vaultState::getIfAvailable, policy::getIfAvailable, endpoints::getIfAvailable,
                leakDetector::getIfAvailable, handlers, limiter, inFlight, json, writer, journal, properties.apiBaseUrl(),
                secretHits, new AgentSelfService(journalQueries::getIfAvailable, limiter, () -> delayDefaults(batches)));
    }

    /**
     * The delay recommendation for {@code me.get} from the batch settings ({@code batches.db}), or {@code null} without
     * a batch store ({@link AgentSelfService} then shows the built-in defaults, as it does when reading fails).
     */
    private static DelayDefaults delayDefaults(ObjectProvider<BatchStore> batches) {
        BatchStore store = batches.getIfAvailable();
        return store == null ? null : store.delayDefaults();
    }

    @Bean
    ApiRequestRejectedHandler apiRequestRejectedHandler(ApiResponseWriter writer, ApiJournal journal) {
        return new ApiRequestRejectedHandler(writer, journal);
    }

    /**
     * Picks the real {@link JournalRecorder} even if the no-op fallback was registered too (bean registration
     * order between packages is not guaranteed); resolved once, on first use.
     */
    static final class RecorderSupplier implements Supplier<JournalRecorder> {
        private final ObjectProvider<JournalRecorder> recorders;
        private volatile JournalRecorder resolved;

        RecorderSupplier(ObjectProvider<JournalRecorder> recorders) {
            this.recorders = recorders;
        }

        @Override
        public JournalRecorder get() {
            JournalRecorder r = resolved;
            if (r == null) {
                r = recorders.orderedStream().filter(x -> !(x instanceof NoopJournalRecorder)).findFirst()
                        .orElse(NoopJournalRecorder.INSTANCE);
                resolved = r;
            }
            return r;
        }
    }
}
