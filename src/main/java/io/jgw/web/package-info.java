/**
 * HTTP layer: agent API controllers ({@code /api/v1/**}), admin UI (Thymeleaf + HTMX), help rendering,
 * security (Host filter, security headers, Spring Security chains), {@code /health}.
 *
 * <p><b>Boundary rules (enforced by {@code ArchitectureTest}):</b> the only package that may depend on every
 * other {@code io.jgw} package. No other package may depend on {@code web}. Authorization, policy checks,
 * parameter validation and limits run in backend services, never in templates.
 */
package io.jgw.web;
