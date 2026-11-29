/**
 * The agent API ({@code /api/v1/**}): one generic dispatcher ({@link io.jgw.web.api.ApiController})
 * routed from the operation catalog ({@link io.jgw.web.api.ApiRoutes}), the request pipeline in the exact order of
 * AGENTS.md §2 ({@link io.jgw.web.api.ApiAuthenticator} for vault and token, {@link io.jgw.web.api.ApiPipeline} for
 * the rest), rate/concurrency limits, the in-flight registry that cancels calls when the vault locks, JSON/stream
 * rendering, error JSON for every failure (including container and firewall errors) and the journal of every call.
 */
package io.jgw.web.api;
