package wyre.messenger;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Background push for Wyre Android. The server sends data-only high-priority
 * messages, so this service receives them with no running WebView — app open,
 * minimized, swiped away, screen off or right after reboot:
 *   type=call        — incoming call notification + full-screen intent
 *   type=call_cancel — stop ringing (answered/declined/hangup/missed)
 *   type=message     — message notification with reply / mark-read actions
 */
public class WyreFirebaseMessagingService extends FirebaseMessagingService {

    public static final String KEY_REPLY_TEXT = "wyre_reply_text";
    private static final String TAG = "WyrePush";

    @Override
    public void onNewToken(String token) {
        if (token == null || token.isEmpty()) return;
        getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                .edit().putString(MainActivity.KEY_FCM_TOKEN, token).apply();
        Log.i(TAG, "fcm token rotated");
        // Rotate the server registration even if the app is not running: the
        // push-action token identifies the account without a session cookie.
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                SharedPreferences prefs = app.getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
                String actionToken = prefs.getString(MainActivity.KEY_ACTION_TOKEN, "");
                if (actionToken.isEmpty()) return;
                String body = "{\"token\":\"" + escape(actionToken) + "\",\"fcmToken\":\"" + escape(token) + "\"}";
                HttpURLConnection connection = Tls.open(MainActivity.SERVER_URL + "/api/push-action/register");
                try {
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream output = connection.getOutputStream()) {
                        output.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                    int code = connection.getResponseCode();
                    Log.i(TAG, "fcm token re-registered, status=" + code);
                } finally {
                    connection.disconnect();
                }
            } catch (Exception error) {
                Log.w(TAG, "fcm token re-register failed: " + error.getClass().getSimpleName());
            }
        }, "wyre-fcm-token").start();
    }

    @Override
    public void onMessageReceived(RemoteMessage message) {
        Map<String, String> data = message.getData();
        if (data == null || data.isEmpty()) return;
        String type = data.get("type");
        if ("call".equals(type)) {
            // Always handled natively: even with the app on screen the native
            // full-screen ring guarantees the incoming-call screen appears.
            Log.i(TAG, "push received: call");
            CallNotificationManager.showIncomingCall(this, data);
        } else if ("call_cancel".equals(type)) {
            String callId = data.get("callId") == null ? "" : data.get("callId");
            String reason = data.get("reason") == null ? "hangup" : data.get("reason");
            Log.i(TAG, "push received: call_cancel");
            CallNotificationManager.cancelIncomingCall(this, callId, reason);
        } else if ("message".equals(type)) {
            if (MainActivity.isWebAppVisible()) {
                Log.i(TAG, "push received: message while app visible — skipped");
                return;
            }
            Log.i(TAG, "push received: message");
            CallNotificationManager.showMessage(this, data);
        } else {
            Log.i(TAG, "push received: ignored type");
        }
    }

    private static String escape(String value) {
        StringBuilder builder = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') builder.append('\\').append(c);
            else if (c == '\n') builder.append("\\n");
            else if (c == '\r') builder.append("\\r");
            else if (c == '\t') builder.append("\\t");
            else if (c < 0x20) builder.append(String.format("\\u%04x", (int) c));
            else builder.append(c);
        }
        return builder.toString();
    }

    /** Latest FCM token, shared with MainActivity for the bridge. */
    public static String storedToken(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        return prefs.getString(MainActivity.KEY_FCM_TOKEN, "");
    }
}
