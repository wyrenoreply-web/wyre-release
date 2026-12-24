package wyre.messenger;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * Full-screen incoming-call screen shown over the lock screen and on top of a
 * sleeping display (via the call notification's full-screen intent). It works
 * without a running WebView: accepting tells the server through the push-action
 * token and then opens MainActivity, which joins the call from wyre.callState.
 */
public class IncomingCallActivity extends Activity {

    private static final String TAG = "WyreCall";
    private String callId = "";
    private boolean busy = false;
    private boolean receiverRegistered = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver finishReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && CallNotificationManager.ACTION_CALL_FINISHED.equals(intent.getAction())) {
                finish();
            }
        }
    };

    private final Runnable timeout = () -> {
        if (isFinishing()) return;
        Log.i(TAG, "incoming call screen timed out");
        CallNotificationManager.cancelIncomingCall(getApplicationContext(), callId, "missed");
        finish();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        showOverLockScreen();

        Intent intent = getIntent();
        callId = intent == null ? "" : safe(intent.getStringExtra("callId"));
        String title = intent == null ? "" : safe(intent.getStringExtra("title"));
        String kind = intent == null ? "audio" : safe(intent.getStringExtra("kind"));
        boolean video = "video".equals(kind);
        if (title.isEmpty()) title = "Входящий звонок";

        SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String activeId = prefs.getString("active_call_id", "");
        if (callId.isEmpty() || (!activeId.isEmpty() && !callId.equals(activeId))) {
            Log.i(TAG, "stale incoming call screen closed");
            finish();
            return;
        }

        setContentView(buildUi(title, video));

        IntentFilter filter = new IntentFilter(CallNotificationManager.ACTION_CALL_FINISHED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(finishReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(finishReceiver, filter);
        }
        receiverRegistered = true;
        handler.postDelayed(timeout, CallNotificationManager.RING_TIMEOUT_MS + 3_000L);
        Log.i(TAG, "incoming call screen shown, video=" + video);
    }

    @SuppressWarnings("deprecation")
    private void showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        // No requestDismissKeyguard here: the screen is shown OVER the secure
        // lock screen (showWhenLocked) and must not be replaced by a PIN prompt.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private View buildUi(String title, boolean video) {
        FrameLayout root = new FrameLayout(this);
        GradientDrawable background = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF0B0C12, 0xFF141A2E, 0xFF0B0C12});
        root.setBackground(background);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        column.setPadding(dp(24), dp(56), dp(24), dp(36));

        TextView badge = new TextView(this);
        badge.setText("WYRE · ВХОДЯЩИЙ ЗВОНОК");
        badge.setTextColor(0xFF9CA3AF);
        badge.setTextSize(12);
        badge.setLetterSpacing(0.12f);
        badge.setGravity(Gravity.CENTER);
        column.addView(badge);

        FrameLayout avatarBox = new FrameLayout(this);
        GradientDrawable avatarBg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF8B5CF6, 0xFF2563EB});
        avatarBg.setShape(GradientDrawable.OVAL);
        TextView avatar = new TextView(this);
        avatar.setText(initialOf(title));
        avatar.setTextColor(Color.WHITE);
        avatar.setTypeface(Typeface.DEFAULT_BOLD);
        avatar.setTextSize(46);
        avatar.setGravity(Gravity.CENTER);
        avatar.setBackground(avatarBg);
        avatarBox.addView(avatar, new FrameLayout.LayoutParams(dp(128), dp(128)));
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(dp(128), dp(128));
        avatarParams.topMargin = dp(56);
        column.addView(avatarBox, avatarParams);

        TextView name = new TextView(this);
        name.setText(title);
        name.setTextColor(0xFFF7F8FC);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextSize(30);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, dp(28), 0, dp(8));
        column.addView(name);

        TextView kindText = new TextView(this);
        kindText.setText(video ? "Входящий видеозвонок" : "Входящий звонок");
        kindText.setTextColor(0xFF9CA3AF);
        kindText.setTextSize(15);
        kindText.setGravity(Gravity.CENTER);
        column.addView(kindText);

        View spacer = new View(this);
        column.addView(spacer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(0, 0, 0, dp(24));

        LinearLayout declineBox = actionButton("Отклонить", 0xFFEF4444, 0xFFFCA5A5, false);
        declineBox.setOnClickListener(view -> decline());
        LinearLayout acceptBox = actionButton("Принять", 0xFF22C55E, 0xFFBBF7D0, true);
        acceptBox.setOnClickListener(view -> accept());

        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        left.rightMargin = dp(14);
        LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        right.leftMargin = dp(14);
        actions.addView(declineBox, left);
        actions.addView(acceptBox, right);
        column.addView(actions, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(column, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    private LinearLayout actionButton(String label, int color, int labelColor, boolean accept) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setClickable(true);
        box.setFocusable(true);
        box.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView circle = new TextView(this);
        circle.setText(accept ? "✓" : "✕");
        circle.setTextColor(Color.WHITE);
        circle.setTextSize(30);
        circle.setTypeface(Typeface.DEFAULT_BOLD);
        circle.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(color);
        circle.setBackground(bg);
        box.addView(circle, new LinearLayout.LayoutParams(dp(78), dp(78)));

        TextView text = new TextView(this);
        text.setText(label);
        text.setTextColor(labelColor);
        text.setTextSize(15);
        text.setGravity(Gravity.CENTER);
        text.setPadding(0, dp(10), 0, 0);
        box.addView(text);
        return box;
    }

    private static String initialOf(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) return "W";
        return trimmed.substring(0, 1).toUpperCase();
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private void accept() {
        if (busy) return;
        busy = true;
        Log.i(TAG, "incoming call accepted from native screen");
        final String targetCallId = callId;
        new Thread(() -> {
            postCallAction(targetCallId, true);
            CallNotificationManager.cancelIncomingCall(getApplicationContext(), targetCallId, "answered");
            Intent open = new Intent(IncomingCallActivity.this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            open.putExtra("callId", targetCallId);
            open.putExtra("autoAccept", true);
            startActivity(open);
            runOnUiThread(this::finish);
        }, "wyre-call-accept").start();
    }

    private void decline() {
        if (busy) return;
        busy = true;
        Log.i(TAG, "incoming call declined from native screen");
        final String targetCallId = callId;
        new Thread(() -> {
            postCallAction(targetCallId, false);
            CallNotificationManager.cancelIncomingCall(getApplicationContext(), targetCallId, "declined");
            runOnUiThread(this::finish);
        }, "wyre-call-decline").start();
    }

    /** Calls /api/push-action/call with the stored opaque action token. */
    private void postCallAction(String targetCallId, boolean accept) {
        try {
            SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
            String actionToken = prefs.getString(MainActivity.KEY_ACTION_TOKEN, "");
            if (actionToken.isEmpty() || targetCallId.isEmpty()) return;
            String body = "{\"token\":\"" + escape(actionToken) + "\",\"callId\":\"" + escape(targetCallId)
                    + "\",\"accept\":" + accept + "}";
            HttpURLConnection connection = Tls.open(MainActivity.SERVER_URL + "/api/push-action/call");
            try {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body.getBytes(StandardCharsets.UTF_8));
                }
                int code = connection.getResponseCode();
                Log.i(TAG, "push-action call response=" + code);
            } finally {
                connection.disconnect();
            }
        } catch (Exception error) {
            Log.w(TAG, "push-action call failed: " + error.getClass().getSimpleName());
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

    @Override
    public void onBackPressed() {
        // Keep ringing in the notification shade; the screen simply collapses.
        finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(timeout);
        if (receiverRegistered) {
            try {
                unregisterReceiver(finishReceiver);
            } catch (Exception ignored) {
            }
            receiverRegistered = false;
        }
        super.onDestroy();
    }
}
