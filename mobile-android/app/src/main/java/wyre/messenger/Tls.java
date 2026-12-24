package wyre.messenger;

import java.net.HttpURLConnection;
import java.net.URL;

/**
 * HTTPS helper for background requests (push actions, APK update).
 * Uses the platform trust store only; self-signed certificates are not trusted.
 */
final class Tls {
    private Tls() {}

    static HttpURLConnection open(String targetUrl) throws Exception {
        URL url = new URL(targetUrl);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(20_000);
        return connection;
    }
}
