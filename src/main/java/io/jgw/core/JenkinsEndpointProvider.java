package io.jgw.core;

/**
 * Port: the configured Jenkins connection. Implemented by {@code vault}; consumed by {@code web}, which puts
 * the endpoint into the {@link OperationContext} (the {@code jenkins} package does not need this port for
 * agent operations; the admin "Test connection" flow may use it).
 */
public interface JenkinsEndpointProvider {

    /**
     * The current endpoint. The returned instance may be {@link JenkinsEndpoint#destroy() destroyed} when the
     * vault locks; callers must not cache it beyond one request.
     *
     * @throws GatewayException {@link ErrorCode#VAULT_LOCKED} when the vault is locked or not initialized;
     *                          {@link GatewayException#jenkinsNotConfigured()} ({@link ErrorCode#UPSTREAM_ERROR})
     *                          when no Jenkins connection is configured yet
     */
    JenkinsEndpoint current();
}
