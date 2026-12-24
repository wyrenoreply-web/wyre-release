package wyre.messenger;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import com.google.firebase.messaging.FirebaseMessaging;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * After a reboot (without opening the app) FCM must be able to reach the
 * install again: channels are recreated and the current registration token is
 * pushed to the server with the stored push-action token.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "WyrePush";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        Log.i(TAG, "boot/package event: refreshing push registration");
        CallNotificationManager.createChannels(context);
        final PendingResult result = goAsync();
        final Context app = context.getApplicationContext();
        try {
            FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> new Thread(() -> {
                try {
                    if (token == null || token.isEmpty()) return;
                    SharedPreferences prefs = app.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
                    prefs.edit().putString(MainActivity.KEY_FCM_TOKEN, token).apply();
                    String actionToken = prefs.getString(MainActivity.KEY_ACTION_TOKEN, "");
                    if (actionToken.isEmpty()) return;
                    String body = "{\"token\":\"" + actionToken + "\",\"fcmToken\":\"" + token + "\"}";
                    HttpURLConnection connection = Tls.open(MainActivity.SERVER_URL + "/api/push-action/register");
                    try {
                        connection.setRequestMethod("POST");
                        connection.setDoOutput(true);
                        connection.setRequestProperty("Content-Type", "application/json");
                        try (OutputStream output = connection.getOutputStream()) {
                            output.write(body.getBytes(StandardCharsets.UTF_8));
                        }
                        Log.i(TAG, "boot push re-register status=" + connection.getResponseCode());
                    } finally {
                        connection.disconnect();
                    }
                } catch (Exception error) {
                    Log.w(TAG, "boot push re-register failed: " + error.getClass().getSimpleName());
                } finally {
                    result.finish();
                }
            }, "wyre-boot-register").start()).addOnFailureListener(error -> {
                Log.w(TAG, "boot token request failed: " + error.getClass().getSimpleName());
                result.finish();
            });
        } catch (Exception error) {
            Log.w(TAG, "boot push refresh unavailable: " + error.getClass().getSimpleName());
            result.finish();
        }
    }
}
