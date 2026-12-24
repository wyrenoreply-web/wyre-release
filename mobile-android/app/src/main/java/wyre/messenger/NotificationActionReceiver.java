package wyre.messenger;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * Notification action buttons (Ответить / Прочитано / Принять / Отклонить).
 * Acts through the server's /api/push-action/* endpoints with the opaque
 * action token the web app handed to the shell — no session cookie needed.
 */
public class NotificationActionReceiver extends BroadcastReceiver {

    public static final String ACTION_READ = "wyre.messenger.ACTION_READ";
    public static final String ACTION_REPLY = "wyre.messenger.ACTION_REPLY";
    public static final String ACTION_CALL = "wyre.messenger.ACTION_CALL";
    private static final String TAG = "WyrePush";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;

        int notificationId = intent.getIntExtra("notificationId", -1);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null && notificationId != -1) manager.cancel(notificationId);

        final PendingResult result = goAsync();
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                SharedPreferences prefs = app.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
                String serverUrl = MainActivity.SERVER_URL;
                String actionToken = prefs.getString(MainActivity.KEY_ACTION_TOKEN, "");

                if (ACTION_CALL.equals(action)) {
                    String callId = intent.getStringExtra("callId");
                    if (callId == null || callId.isEmpty()) return;
                    boolean accept = intent.getBooleanExtra("accept", false);
                    // Drop the ring immediately, even before the network answers.
                    CallNotificationManager.cancelIncomingCall(app, callId, accept ? "answered" : "declined");
                    if (!actionToken.isEmpty()) {
                        String body = "{\"token\":\"" + escape(actionToken) + "\",\"callId\":\"" + escape(callId)
                                + "\",\"accept\":" + accept + "}";
                        post(serverUrl, "/api/push-action/call", body);
                    }
                    if (accept) {
                        // Open the app: it joins the call from wyre.callState. If the
                        // push-action request failed, the web client accepts again
                        // with the session cookie (acceptCall is idempotent).
                        Intent open = new Intent(app, MainActivity.class);
                        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        open.putExtra("callId", callId);
                        open.putExtra("autoAccept", true);
                        app.startActivity(open);
                    }
                    return;
                }

                if (actionToken.isEmpty()) return;
                String endpoint;
                String body;
                if (ACTION_READ.equals(action)) {
                    String chatId = intent.getStringExtra("chatId");
                    if (chatId == null || chatId.isEmpty()) return;
                    endpoint = "/api/push-action/read";
                    body = "{\"token\":\"" + escape(actionToken) + "\",\"chatId\":\"" + escape(chatId) + "\"}";
                } else if (ACTION_REPLY.equals(action)) {
                    String chatId = intent.getStringExtra("chatId");
                    CharSequence text = getReplyText(intent);
                    if (chatId == null || chatId.isEmpty() || text == null || text.length() == 0) return;
                    endpoint = "/api/push-action/reply";
                    body = "{\"token\":\"" + escape(actionToken) + "\",\"chatId\":\"" + escape(chatId)
                            + "\",\"text\":\"" + escape(text.toString()) + "\"}";
                } else {
                    return;
                }
                post(serverUrl, endpoint, body);
            } catch (Exception error) {
                // A failed notification action is simply dropped; the user can
                // always act inside the app.
                Log.w(TAG, "notification action failed: " + error.getClass().getSimpleName());
            } finally {
                result.finish();
            }
        }, "wyre-push-action").start();
    }

    private static CharSequence getReplyText(Intent intent) {
        android.os.Bundle results = android.app.RemoteInput.getResultsFromIntent(intent);
        if (results == null) return null;
        return results.getCharSequence(WyreFirebaseMessagingService.KEY_REPLY_TEXT);
    }

    private static void post(String serverUrl, String endpoint, String jsonBody) throws Exception {
        String url = serverUrl + endpoint;
        HttpURLConnection connection = Tls.open(url);
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(bytes);
            }
            int code = connection.getResponseCode();
            Log.i(TAG, "push-action response=" + code);
        } finally {
            connection.disconnect();
        }
    }

    /** Minimal JSON string escaping for token/chatId/text values. */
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
}
