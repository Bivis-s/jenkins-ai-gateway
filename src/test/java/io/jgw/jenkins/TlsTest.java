package io.jgw.jenkins;

import static org.assertj.core.api.Assertions.assertThat;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.Limits;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TLS verification (AGENTS.md §2 invariant 5, acceptance criterion 8): certificates are generated with the JDK's {@code keytool}
 * (Bouncy Castle PKIX is not on the classpath): a test CA, a server certificate for 127.0.0.1 signed by it, and a
 * second server certificate for another host name signed by the same CA.
 */
class TlsTest {

    private static final String PASS = "changeit";
    @TempDir
    static Path dir;
    static String caPem;
    static FakeJenkins good;
    static FakeJenkins wrongHost;

    @BeforeAll
    static void certificates() throws Exception {
        keytool("-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=JGW Test CA",
                "-ext", "bc:c", "-validity", "2", "-keystore", p("ca.p12"), "-storepass", PASS, "-storetype", "PKCS12");
        keytool("-exportcert", "-rfc", "-alias", "ca", "-keystore", p("ca.p12"), "-storepass", PASS, "-file", p("ca.pem"));
        caPem = Files.readString(dir.resolve("ca.pem"), StandardCharsets.US_ASCII);
        server("good", "ip:127.0.0.1,dns:localhost");
        server("wrong", "dns:other.example");
        good = FakeJenkins.https(sslContext("good"));
        wrongHost = FakeJenkins.https(sslContext("wrong"));
        for (FakeJenkins j : List.of(good, wrongHost)) {
            j.on("GET", "/whoAmI/api/json", ex -> FakeJenkins.respond(ex, 200, "application/json",
                    "{\"name\":\"gateway-test\",\"authenticated\":true,\"anonymous\":false}", "X-Jenkins", "2.580.2"));
            Fixtures.freestyle(j);
        }
    }

    @AfterAll
    static void stop() {
        good.close();
        wrongHost.close();
    }

    private static String p(String name) {
        return dir.resolve(name).toString();
    }

    private static void server(String name, String san) throws Exception {
        String ks = p(name + ".p12");
        keytool("-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + name,
                "-validity", "2", "-keystore", ks, "-storepass", PASS, "-storetype", "PKCS12");
        keytool("-certreq", "-alias", "server", "-keystore", ks, "-storepass", PASS, "-file", p(name + ".csr"));
        keytool("-gencert", "-alias", "ca", "-keystore", p("ca.p12"), "-storepass", PASS, "-infile", p(name + ".csr"),
                "-outfile", p(name + ".pem"), "-rfc", "-ext", "san=" + san, "-validity", "2");
        keytool("-importcert", "-alias", "ca", "-keystore", ks, "-storepass", PASS, "-file", p("ca.pem"), "-noprompt");
        keytool("-importcert", "-alias", "server", "-keystore", ks, "-storepass", PASS, "-file", p(name + ".pem"));
    }

    private static SSLContext sslContext(String name) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve(name + ".p12"))) {
            ks.load(in, PASS.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASS.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    private static void keytool(String... args) throws IOException, InterruptedException {
        String exe = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").toLowerCase().contains("win") ? "keytool.exe" : "keytool").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        cmd.addAll(List.of(args));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!proc.waitFor(60, TimeUnit.SECONDS) || proc.exitValue() != 0) {
            throw new IllegalStateException("keytool failed: " + String.join(" ", args) + "\n" + out);
        }
    }

    private static final Map<String, String> JOB = Map.of("job", "demo/freestyle-params");

    @Test
    void untrustedCertificateIsRejected() {
        try (Harness h = new Harness(good.baseUrl())) {
            good.clearRequests();
            GatewayException e = h.fail("jobs.get", JOB);
            assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(e.getMessage()).contains("TLS");
            assertThat(good.requests()).isEmpty(); // nothing (no Authorization header) reached the server
        }
    }

    @Test
    void customCaPemIsAccepted() {
        try (Harness h = new Harness(good.baseUrl())) {
            h.endpoint = Harness.endpoint(good.baseUrl(), caPem);
            assertThat(h.json("jobs.get", JOB).get("fullName")).isEqualTo("demo/freestyle-params");
        }
    }

    @Test
    void hostNameMismatchIsRejectedEvenWithTrustedCa() {
        try (Harness h = new Harness(wrongHost.baseUrl())) {
            wrongHost.clearRequests();
            h.endpoint = Harness.endpoint(wrongHost.baseUrl(), caPem);
            GatewayException e = h.fail("jobs.get", JOB);
            assertThat(e.code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
            assertThat(wrongHost.requests()).isEmpty();
        }
    }

    @Test
    void invalidPemIsAConfigurationError() {
        try (Harness h = new Harness(good.baseUrl())) {
            h.endpoint = Harness.endpoint(good.baseUrl(), "-----BEGIN CERTIFICATE-----\nnot base64!\n-----END CERTIFICATE-----");
            assertThat(h.fail("jobs.get", JOB).code()).isEqualTo(ErrorCode.UPSTREAM_ERROR);
        }
    }

    @Test
    void connectionTesterExplainsTlsFailure() {
        try (Harness h = new Harness(good.baseUrl())) {
            JenkinsConnectionTester tester = new JenkinsConnectionTester(h.factory);
            JenkinsConnectionTester.Result bad = tester.test(Harness.endpoint(good.baseUrl(), null), Limits.defaults());
            assertThat(bad.ok()).isFalse();
            assertThat(bad.message()).contains("TLS verification failed");
            JenkinsConnectionTester.Result ok = tester.test(Harness.endpoint(good.baseUrl(), caPem), Limits.defaults());
            assertThat(ok.ok()).isTrue();
            assertThat(ok.jenkinsVersion()).isEqualTo("2.580.2");
            JenkinsConnectionTester.Result mismatch = tester.test(Harness.endpoint(wrongHost.baseUrl(), caPem), Limits.defaults());
            assertThat(mismatch.ok()).isFalse();
            assertThat(mismatch.message()).contains("TLS verification failed");
        }
    }
}
