package io.jgw.web.security;

import io.jgw.core.AgentPrincipal;
import java.util.List;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * Spring Security authentication of an agent (valid bearer token) for the {@code /api/**} chain. Holds only the
 * principal (token name and id), never the token. Grants the single authority {@value #AUTHORITY}, which no
 * other authentication (e.g. an admin UI session) has. It is kept only for the current request (request
 * attribute repository), never in a session.
 */
public final class AgentAuthentication extends AbstractAuthenticationToken {

    /** The only authority accepted by the API chain. */
    public static final String AUTHORITY = "JGW_AGENT_API";

    private final AgentPrincipal principal;

    public AgentAuthentication(AgentPrincipal principal) {
        super(List.of(new SimpleGrantedAuthority(AUTHORITY)));
        this.principal = principal;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return null;
    }

    @Override
    public AgentPrincipal getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.name();
    }
}
