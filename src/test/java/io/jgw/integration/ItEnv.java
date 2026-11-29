package io.jgw.integration;

import java.net.URI;

/**
 * Where the disposable test Jenkins of {@code compose.test.yaml} is. Same overrides as
 * {@code io.jgw.jenkins.JenkinsIntegrationTest}: system properties {@code jgw.it.jenkinsUrl}, {@code jgw.it.user},
 * {@code jgw.it.token} or environment {@code JGW_IT_JENKINS_URL}, {@code JGW_IT_USER}, {@code JGW_IT_TOKEN}.
 */
final class ItEnv {

    static final String JENKINS_URL = cfg("jgw.it.jenkinsUrl", "JGW_IT_JENKINS_URL", "http://127.0.0.1:18090");
    static final String JENKINS_USER = cfg("jgw.it.user", "JGW_IT_USER", "gateway-test");
    static final String JENKINS_TOKEN = cfg("jgw.it.token", "JGW_IT_TOKEN", "11aabbccddeeff00112233445566778899");
    /** {@code host:port} of the Jenkins base URL; must never appear in an agent-visible response. */
    static final String JENKINS_AUTHORITY = URI.create(JENKINS_URL).getRawAuthority();

    /** Master password of every test vault (must never appear in the process output). */
    static final String MASTER_PASSWORD = "It-master-pass-7Qx9-unique";

    private ItEnv() {
    }

    private static String cfg(String prop, String env, String def) {
        String v = System.getProperty(prop);
        if (v == null || v.isBlank()) {
            v = System.getenv(env);
        }
        return v == null || v.isBlank() ? def : v;
    }
}
