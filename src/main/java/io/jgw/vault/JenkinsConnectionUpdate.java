package io.jgw.vault;

/**
 * Form data of the Jenkins screen.
 *
 * @param url            absolute {@code https://} base URL ({@code http://} only with {@code allowPlainHttp});
 *                       no user info, query or fragment
 * @param username       Jenkins user name
 * @param newApiToken    new API token, or {@code null}/empty to keep the stored one. Required on first
 *                       configuration and whenever the URL origin (scheme, host, port) changes. Caller-owned:
 *                       the vault copies it and does not wipe the caller's array.
 * @param caPem          additional trusted CA certificate(s) in PEM, or {@code null}/blank for none
 * @param allowPlainHttp administrator explicitly allows {@code http://} (token travels unencrypted)
 */
public record JenkinsConnectionUpdate(String url, String username, char[] newApiToken, String caPem,
                                      boolean allowPlainHttp) {

    boolean hasNewToken() {
        return newApiToken != null && newApiToken.length > 0;
    }

    /** Never prints the token. */
    @Override
    public String toString() {
        return "JenkinsConnectionUpdate[url=" + url + ", username=" + username + ", newApiToken="
                + (hasNewToken() ? "<redacted>" : "none") + ", caPem=" + (caPem == null || caPem.isBlank() ? "none" : "set")
                + ", allowPlainHttp=" + allowPlainHttp + "]";
    }
}
