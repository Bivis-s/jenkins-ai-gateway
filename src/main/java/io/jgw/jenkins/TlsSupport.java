package io.jgw.jenkins;

import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * TLS configuration for the Jenkins client (AGENTS.md §2 invariant 5).
 *
 * <p><b>Decision: a custom CA PEM is <i>added</i> to the JDK default trust anchors</b> (it does not replace them).
 * The typical use is a corporate CA for an internal Jenkins; additive trust keeps a publicly certified Jenkins
 * working when an administrator also pastes the corporate CA. Certificate path validation and host name
 * verification ({@code endpointIdentificationAlgorithm=HTTPS}) are always performed by the JDK's PKIX trust
 * managers; there is no "trust all" mode and no way to switch verification off.
 */
final class TlsSupport {

    /** Upper bound for the PEM text and the number of certificates in it. */
    static final int MAX_PEM_CHARS = 512 * 1024;
    static final int MAX_CERTIFICATES = 50;

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\\s]+?)-----END CERTIFICATE-----");

    private TlsSupport() {
    }

    /** SSL parameters: TLS 1.2/1.3 only, host name verification on. */
    static SSLParameters sslParameters(SSLContext ctx) {
        SSLParameters p = ctx.getDefaultSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        List<String> protocols = new ArrayList<>();
        for (String proto : p.getProtocols()) {
            if (proto.equals("TLSv1.3") || proto.equals("TLSv1.2")) {
                protocols.add(proto);
            }
        }
        p.setProtocols(protocols.toArray(String[]::new));
        return p;
    }

    /**
     * Builds an SSL context trusting the JDK default CAs plus the CAs in {@code caPem} (if non-null).
     *
     * @throws UpstreamException kind CONFIG if the PEM is invalid
     */
    static SSLContext sslContext(String caPem) {
        try {
            X509ExtendedTrustManager defaults = trustManager(null);
            X509ExtendedTrustManager trust = defaults;
            if (caPem != null) {
                List<X509Certificate> cas = parsePem(caPem);
                KeyStore ks = KeyStore.getInstance("PKCS12");
                ks.load(null, null);
                for (int i = 0; i < cas.size(); i++) {
                    ks.setCertificateEntry("custom-ca-" + i, cas.get(i));
                }
                trust = new CompositeTrustManager(defaults, trustManager(ks));
            }
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{trust}, null);
            return ctx;
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw UpstreamException.of(UpstreamException.Kind.CONFIG,
                    "The gateway could not set up TLS for the Jenkins connection.", 0, e);
        }
    }

    /** Parses all {@code CERTIFICATE} blocks of a PEM text. */
    static List<X509Certificate> parsePem(String pem) {
        if (pem.length() > MAX_PEM_CHARS) {
            throw invalidPem();
        }
        List<X509Certificate> out = new ArrayList<>();
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Matcher m = PEM_BLOCK.matcher(pem);
            while (m.find()) {
                if (out.size() >= MAX_CERTIFICATES) {
                    throw invalidPem();
                }
                byte[] der = Base64.getMimeDecoder().decode(m.group(1).replaceAll("\\s", ""));
                out.add((X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der)));
            }
        } catch (CertificateException | IllegalArgumentException e) {
            throw invalidPem();
        }
        if (out.isEmpty()) {
            throw invalidPem();
        }
        return out;
    }

    private static UpstreamException invalidPem() {
        return UpstreamException.of(UpstreamException.Kind.CONFIG,
                "The custom CA certificate (PEM) configured for Jenkins is invalid.");
    }

    private static X509ExtendedTrustManager trustManager(KeyStore ks) throws GeneralSecurityException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(ks);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509ExtendedTrustManager x) {
                return x;
            }
        }
        throw new GeneralSecurityException("no X509ExtendedTrustManager");
    }

    /**
     * Accepts a server chain if either delegate accepts it. Both delegates are JDK PKIX trust managers that
     * perform host name verification themselves for the SSLEngine/Socket variants used by the HTTP client.
     */
    private static final class CompositeTrustManager extends X509ExtendedTrustManager {
        private final X509ExtendedTrustManager first;
        private final X509ExtendedTrustManager second;

        CompositeTrustManager(X509ExtendedTrustManager first, X509ExtendedTrustManager second) {
            this.first = first;
            this.second = second;
        }

        @FunctionalInterface
        private interface Check {
            void run(X509ExtendedTrustManager tm) throws CertificateException;
        }

        private void either(Check check) throws CertificateException {
            try {
                check.run(first);
            } catch (CertificateException e1) {
                try {
                    check.run(second);
                } catch (CertificateException e2) {
                    e2.addSuppressed(e1);
                    throw e2;
                }
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            either(tm -> tm.checkServerTrusted(chain, authType, engine));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            either(tm -> tm.checkServerTrusted(chain, authType, socket));
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            // No connection context means no host name check is possible: refuse.
            throw new CertificateException("server certificate checks require a connection context");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("client certificates are not accepted");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("client certificates are not accepted");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("client certificates are not accepted");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            X509Certificate[] a = first.getAcceptedIssuers();
            X509Certificate[] b = second.getAcceptedIssuers();
            X509Certificate[] all = new X509Certificate[a.length + b.length];
            System.arraycopy(a, 0, all, 0, a.length);
            System.arraycopy(b, 0, all, a.length, b.length);
            return all;
        }
    }
}
