package wyre.messenger;

import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * HTTPS helper for background requests (push actions, APK update).
 *
 * Self-signed trust is narrow on purpose: only when the user enabled it for
 * this server, only for the configured server host and only for a single
 * self-signed leaf certificate. Everything else goes through the platform
 * trust store — never accept-all.
 */
final class Tls {
    private Tls() {}

    static HttpURLConnection open(String targetUrl, String serverUrl, boolean trustSelfSigned) throws Exception {
        URL url = new URL(targetUrl);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        // Redirects are not followed: the narrow self-signed trust must stay bound
        // to the host that was checked here.
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(20_000);
        if (connection instanceof HttpsURLConnection && trustSelfSigned && isServerHost(url, serverUrl)) {
            HttpsURLConnection https = (HttpsURLConnection) connection;
            https.setSSLSocketFactory(selfSignedSocketFactory());
            https.setHostnameVerifier(HttpsURLConnection.getDefaultHostnameVerifier());
        }
        return connection;
    }

    static boolean isServerHost(URL url, String serverUrl) {
        try {
            URL server = new URL(serverUrl);
            return url.getHost() != null && url.getHost().equalsIgnoreCase(server.getHost());
        } catch (Exception error) {
            return false;
        }
    }

    private static SSLSocketFactory selfSignedSocketFactory() throws Exception {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        final X509TrustManager system = firstTrustManager(factory.getTrustManagers());
        final X509TrustManager narrow = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                system.checkClientTrusted(chain, authType);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                try {
                    system.checkServerTrusted(chain, authType);
                    return;
                } catch (CertificateException systemRejected) {
                    if (chain != null && chain.length == 1 && isSelfSigned(chain[0])) return;
                    throw systemRejected;
                }
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return system.getAcceptedIssuers();
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{narrow}, new SecureRandom());
        return context.getSocketFactory();
    }

    private static boolean isSelfSigned(X509Certificate cert) {
        try {
            return cert.getSubjectX500Principal().equals(cert.getIssuerX500Principal());
        } catch (Exception error) {
            return false;
        }
    }

    private static X509TrustManager firstTrustManager(TrustManager[] managers) {
        for (TrustManager manager : managers) {
            if (manager instanceof X509TrustManager) return (X509TrustManager) manager;
        }
        throw new IllegalStateException("No X509TrustManager available");
    }
}
