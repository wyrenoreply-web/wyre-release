package wyre.messenger;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import java.util.Map;

/**
 * Builds and cancels every Wyre notification in one place:
 * - incoming call: CallStyle with "Принять / Отклонить", full-screen intent over
 *   the lock screen, ringtone + vibration channel, dedupe by callId, timeout alarm;
 * - call cancel: removes the ring, posts a missed-call notification when needed;
 * - message: high-importance channel with reply / mark-read actions;
 * - ongoing call: low-importance foreground-service notification.
 */
public final class CallNotificationManager {

    public static final String CHANNEL_CALLS = "wyre_calls_v2";
    public static final String CHANNEL_MESSAGES = "wyre_messages_v2";
    public static final String CHANNEL_MISSED = "wyre_missed_v2";
    public static final String CHANNEL_ONGOING = "wyre_call_ongoing_v1";

    public static final int CALL_NOTIFICATION_ID = 90001;
    public static final int ONGOING_NOTIFICATION_ID = 90002;
    public static final int MESSAGE_NOTIFICATION_BASE = 20000;
    public static final int MISSED_NOTIFICATION_BASE = 30000;

    public static final long RING_TIMEOUT_MS = 65_000L;

    public static final String ACTION_CALL_FINISHED = "wyre.messenger.ACTION_CALL_FINISHED";
    public static final String ACTION_CALL_TIMEOUT = "wyre.messenger.ACTION_CALL_TIMEOUT";

    private static final String PREFS = MainActivity.PREFS;
    private static final String KEY_ACTIVE_CALL_ID = "active_call_id";
    private static final String KEY_ACTIVE_CALL_AT = "active_call_at";
    private static final String KEY_ACTIVE_CALL_TITLE = "active_call_title";
    private static final String KEY_ACTIVE_CALL_KIND = "active_call_kind";
    private static final String KEY_ACTIVE_CALL_CHAT = "active_call_chat";
    private static final String TAG = "WyrePush";

    private CallNotificationManager() {}

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String safe(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** Creates (and migrates) all notification channels. Safe to call repeatedly. */
    public static void createChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        // Old v1 channels had no ringtone/audio attributes and cannot be edited
        // in place: drop them so the system does not keep a silent "Звонки".
        try {
            manager.deleteNotificationChannel("wyre_calls");
            manager.deleteNotificationChannel("wyre_messages");
        } catch (Exception ignored) {
        }

        NotificationChannel calls = new NotificationChannel(CHANNEL_CALLS, "Входящие звонки", NotificationManager.IMPORTANCE_HIGH);
        calls.setDescription("Звонки Wyre: рингтон, вибрация и экран входящего звонка");
        calls.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        calls.enableVibration(true);
        calls.setVibrationPattern(new long[]{0, 900, 600, 900, 600, 900});
        calls.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        calls.setBypassDnd(false);
        calls.setShowBadge(true);
        manager.createNotificationChannel(calls);

        NotificationChannel messages = new NotificationChannel(CHANNEL_MESSAGES, "Сообщения", NotificationManager.IMPORTANCE_HIGH);
        messages.setDescription("Новые сообщения в чатах");
        messages.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        messages.enableVibration(true);
        messages.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        manager.createNotificationChannel(messages);

        NotificationChannel missed = new NotificationChannel(CHANNEL_MISSED, "Пропущенные звонки", NotificationManager.IMPORTANCE_HIGH);
        missed.setDescription("Уведомления о пропущенных звонках");
        missed.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null);
        missed.enableVibration(true);
        missed.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        manager.createNotificationChannel(missed);

        NotificationChannel ongoing = new NotificationChannel(CHANNEL_ONGOING, "Активный звонок", NotificationManager.IMPORTANCE_LOW);
        ongoing.setDescription("Постоянное уведомление во время разговора");
        ongoing.setSound(null, null);
        ongoing.enableVibration(false);
        ongoing.setShowBadge(false);
        ongoing.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        manager.createNotificationChannel(ongoing);
    }

    private static PendingIntent activityIntent(Context context, int requestCode, Intent intent) {
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent broadcastIntent(Context context, int requestCode, Intent intent) {
        return PendingIntent.getBroadcast(context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * Android 12+ (enforced strictly on Android 15) requires the PendingIntent
     * attached to a RemoteInput action to be MUTABLE, otherwise
     * NotificationManager.notify() throws IllegalArgumentException and crashes
     * the FCM service. Used only for the "Ответить" action.
     */
    private static PendingIntent remoteInputIntent(Context context, int requestCode, Intent intent) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(context, requestCode, intent, flags);
    }

    /* ------------------------------------------------------------ incoming call */

    /** Shows the incoming-call notification once per callId (duplicate FCM pushes are ignored). */
    public static synchronized void showIncomingCall(Context context, Map<String, String> data) {
        createChannels(context);
        String callId = safe(data.get("callId"));
        if (callId.isEmpty()) {
            Log.w(TAG, "call push without callId ignored");
            return;
        }
        String title = safe(data.get("title"), "Входящий звонок");
        String body = safe(data.get("body"), "Вам звонят");
        String kind = safe(data.get("kind"), "audio");
        String chatId = safe(data.get("chatId"));
        boolean video = "video".equals(kind);

        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        String activeId = prefs.getString(KEY_ACTIVE_CALL_ID, "");
        long activeAt = prefs.getLong(KEY_ACTIVE_CALL_AT, 0);
        if (callId.equals(activeId) && now - activeAt < RING_TIMEOUT_MS) {
            Log.i(TAG, "duplicate call push ignored");
            return;
        }

        // A new call replaces any previous ring, alarm and incoming-call screen.
        cancelCallInternal(context, false);
        prefs.edit()
                .putString(KEY_ACTIVE_CALL_ID, callId)
                .putLong(KEY_ACTIVE_CALL_AT, now)
                .putString(KEY_ACTIVE_CALL_TITLE, title)
                .putString(KEY_ACTIVE_CALL_KIND, kind)
                .putString(KEY_ACTIVE_CALL_CHAT, chatId)
                .apply();

        Intent fullScreen = new Intent(context, IncomingCallActivity.class);
        fullScreen.putExtra("callId", callId);
        fullScreen.putExtra("title", title);
        fullScreen.putExtra("body", body);
        fullScreen.putExtra("kind", kind);
        fullScreen.putExtra("chatId", chatId);
        fullScreen.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent fullScreenIntent = activityIntent(context, CALL_NOTIFICATION_ID + 1, fullScreen);

        Intent openApp = new Intent(context, MainActivity.class);
        openApp.putExtra("callId", callId);
        PendingIntent contentIntent = activityIntent(context, CALL_NOTIFICATION_ID, openApp);

        Intent decline = new Intent(context, NotificationActionReceiver.class);
        decline.setAction(NotificationActionReceiver.ACTION_CALL);
        decline.putExtra("callId", callId);
        decline.putExtra("accept", false);
        decline.putExtra("notificationId", CALL_NOTIFICATION_ID);
        PendingIntent declineIntent = broadcastIntent(context, CALL_NOTIFICATION_ID + 2, decline);

        // Accept goes straight to MainActivity (an activity PendingIntent, not a
        // broadcast trampoline): Android 12+ forbids starting activities from a
        // broadcast that was triggered by a notification action.
        Intent accept = new Intent(context, MainActivity.class);
        accept.putExtra("callId", callId);
        accept.putExtra("autoAccept", true);
        PendingIntent acceptIntent = activityIntent(context, CALL_NOTIFICATION_ID + 3, accept);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_CALLS)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle(title)
                .setContentText(video ? "Входящий видеозвонок" : body)
                .setContentIntent(contentIntent)
                .setFullScreenIntent(fullScreenIntent, true)
                .setCategory(Notification.CATEGORY_CALL)
                .setOngoing(true)
                .setAutoCancel(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(0xFF8B5CF6)
                .setWhen(now)
                .setShowWhen(true)
                .setTimeoutAfter(RING_TIMEOUT_MS + 5_000L);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Person caller = new Person.Builder()
                    .setName(title)
                    .setImportant(true)
                    .setKey(callId)
                    .build();
            builder.setStyle(Notification.CallStyle.forIncomingCall(caller, declineIntent, acceptIntent));
        } else {
            builder.addAction(new Notification.Action.Builder(
                            android.R.drawable.ic_menu_close_clear_cancel, "Отклонить", declineIntent).build())
                    .addAction(new Notification.Action.Builder(
                            android.R.drawable.ic_menu_call, "Принять", acceptIntent).build());
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setPriority(Notification.PRIORITY_MAX);
        }

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(CALL_NOTIFICATION_ID, builder.build());
            } catch (Exception error) {
                Log.e(TAG, "incoming call notify failed: " + error.getClass().getSimpleName());
            }
        }
        scheduleTimeout(context, callId);
        Log.i(TAG, "incoming call notification shown, video=" + video);
    }

    private static void scheduleTimeout(Context context, String callId) {
        try {
            AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarms == null) return;
            Intent intent = new Intent(context, CallTimeoutReceiver.class);
            intent.setAction(ACTION_CALL_TIMEOUT);
            intent.putExtra("callId", callId);
            PendingIntent pending = PendingIntent.getBroadcast(context, CALL_NOTIFICATION_ID + 4, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long at = System.currentTimeMillis() + RING_TIMEOUT_MS + 2_000L;
            boolean exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (exact) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
                else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending);
            } else {
                alarms.set(AlarmManager.RTC_WAKEUP, at, pending);
            }
        } catch (Exception error) {
            Log.w(TAG, "call timeout alarm not scheduled: " + error.getClass().getSimpleName());
        }
    }

    private static void cancelTimeout(Context context) {
        try {
            AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarms == null) return;
            Intent intent = new Intent(context, CallTimeoutReceiver.class);
            intent.setAction(ACTION_CALL_TIMEOUT);
            PendingIntent pending = PendingIntent.getBroadcast(context, CALL_NOTIFICATION_ID + 4, intent,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            if (pending != null) {
                alarms.cancel(pending);
                pending.cancel();
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Handles a call_cancel push (answered / declined / hangup / missed) or a
     * local cancel. Stale cancels for another callId are ignored.
     */
    public static synchronized void cancelIncomingCall(Context context, String callId, String reason) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String activeId = prefs.getString(KEY_ACTIVE_CALL_ID, "");
        if (activeId.isEmpty()) {
            // Nothing ringing: still clear the notification slot defensively.
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.cancel(CALL_NOTIFICATION_ID);
            return;
        }
        if (callId != null && !callId.isEmpty() && !callId.equals(activeId)) {
            Log.i(TAG, "stale call_cancel ignored");
            return;
        }
        boolean missed = "missed".equals(reason);
        String title = prefs.getString(KEY_ACTIVE_CALL_TITLE, "Wyre");
        String kind = prefs.getString(KEY_ACTIVE_CALL_KIND, "audio");
        String chatId = prefs.getString(KEY_ACTIVE_CALL_CHAT, "");
        cancelCallInternal(context, false);
        if (missed) showMissedCall(context, activeId, title, kind, chatId);
        Log.i(TAG, "call notification cancelled, missed=" + missed);
    }

    private static void cancelCallInternal(Context context, boolean clearAlarmOnly) {
        cancelTimeout(context);
        if (clearAlarmOnly) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(CALL_NOTIFICATION_ID);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
                .remove(KEY_ACTIVE_CALL_ID)
                .putLong(KEY_ACTIVE_CALL_AT, 0)
                .apply();
        // Tell a visible IncomingCallActivity to close itself.
        try {
            Intent finished = new Intent(ACTION_CALL_FINISHED);
            finished.setPackage(context.getPackageName());
            context.sendBroadcast(finished);
        } catch (Exception ignored) {
        }
    }

    /** Called by the timeout alarm when no call_cancel push arrived in time. */
    public static synchronized void handleTimeout(Context context, String callId) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String activeId = prefs.getString(KEY_ACTIVE_CALL_ID, "");
        if (activeId.isEmpty() || (callId != null && !callId.isEmpty() && !callId.equals(activeId))) return;
        cancelIncomingCall(context, activeId, "missed");
    }

    private static void showMissedCall(Context context, String callId, String title, String kind, String chatId) {
        createChannels(context);
        int id = MISSED_NOTIFICATION_BASE + ((callId == null ? 0 : callId.hashCode()) & 0x7fff);
        Intent open = new Intent(context, MainActivity.class);
        open.putExtra("chat", safe(chatId));
        PendingIntent contentIntent = activityIntent(context, id, open);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_MISSED)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.sym_call_missed)
                .setContentTitle("Пропущенный звонок")
                .setContentText(title + ("video".equals(kind) ? " · видеозвонок" : ""))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MISSED_CALL);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setPriority(Notification.PRIORITY_HIGH);
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(id, builder.build());
            } catch (Exception error) {
                Log.e(TAG, "missed call notify failed: " + error.getClass().getSimpleName());
            }
        }
    }

    /* ------------------------------------------------------------ messages */

    /** Shows a message notification; repeated FCM retries with the same eventId are ignored. */
    public static synchronized void showMessage(Context context, Map<String, String> data) {
        createChannels(context);
        String title = safe(data.get("title"), "Wyre");
        String body = safe(data.get("body"), "Новое сообщение");
        String chatId = safe(data.get("chatId"));
        String eventId = safe(data.get("eventId"), title + body);
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String seenKey = "seen_msg_" + (chatId.isEmpty() ? "common" : chatId);
        if (eventId.equals(prefs.getString(seenKey, ""))) {
            Log.i(TAG, "duplicate message push ignored");
            return;
        }
        prefs.edit().putString(seenKey, eventId).apply();

        int notificationId = MESSAGE_NOTIFICATION_BASE + (chatId.isEmpty() ? (eventId.hashCode() & 0x7fff) : (chatId.hashCode() & 0x7fff));

        Intent open = new Intent(context, MainActivity.class);
        open.putExtra("chat", chatId);
        PendingIntent contentIntent = activityIntent(context, notificationId, open);

        Intent read = new Intent(context, NotificationActionReceiver.class);
        read.setAction(NotificationActionReceiver.ACTION_READ);
        read.putExtra("chatId", chatId);
        read.putExtra("notificationId", notificationId);
        PendingIntent readIntent = broadcastIntent(context, notificationId + 1, read);

        Intent reply = new Intent(context, NotificationActionReceiver.class);
        reply.setAction(NotificationActionReceiver.ACTION_REPLY);
        reply.putExtra("chatId", chatId);
        reply.putExtra("notificationId", notificationId);
        PendingIntent replyIntent = remoteInputIntent(context, notificationId + 2, reply);

        RemoteInput remoteInput = new RemoteInput.Builder(WyreFirebaseMessagingService.KEY_REPLY_TEXT)
                .setLabel("Ответить")
                .build();
        Notification.Action replyAction = new Notification.Action.Builder(
                android.R.drawable.ic_menu_edit, "Ответить", replyIntent)
                .addRemoteInput(remoteInput)
                .build();
        Notification.Action readAction = new Notification.Action.Builder(
                android.R.drawable.ic_menu_agenda, "Прочитано", readIntent)
                .build();

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_MESSAGES)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setColor(0xFF8B5CF6)
                .addAction(replyAction)
                .addAction(readAction);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            builder.setPriority(Notification.PRIORITY_HIGH);
        }
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(notificationId, builder.build());
                Log.i(TAG, "message notification shown, hasChat=" + !chatId.isEmpty());
            } catch (Exception error) {
                // Never let a notification failure crash the FCM service and
                // take the whole process (and future pushes) down with it.
                Log.e(TAG, "message notify failed: " + error.getClass().getSimpleName());
            }
        }
    }

    /* ------------------------------------------------------------ ongoing call */

    public static Notification buildOngoingNotification(Context context, boolean video) {
        createChannels(context);
        Intent open = new Intent(context, MainActivity.class);
        PendingIntent contentIntent = activityIntent(context, ONGOING_NOTIFICATION_ID, open);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_ONGOING)
                : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle(video ? "Идёт видеозвонок" : "Идёт звонок")
                .setContentText("Wyre · нажмите, чтобы вернуться")
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setAutoCancel(false)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(0xFF8B5CF6);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setPriority(Notification.PRIORITY_LOW);
        return builder.build();
    }

    /* ------------------------------------------------------------ diagnostics */

    public static void showTestMessage(Context context) {
        Map<String, String> data = new java.util.HashMap<>();
        data.put("type", "message");
        data.put("title", "Wyre · проверка");
        data.put("body", "Тестовое уведомление о сообщении");
        data.put("chatId", "test-chat");
        data.put("eventId", "test-msg-" + System.currentTimeMillis());
        showMessage(context, data);
    }

    public static void showTestCall(Context context) {
        Map<String, String> data = new java.util.HashMap<>();
        data.put("type", "call");
        data.put("callId", "test-call-" + System.currentTimeMillis());
        data.put("title", "Проверка звонка");
        data.put("body", "Тестовый входящий звонок");
        data.put("kind", "audio");
        data.put("chatId", "");
        showIncomingCall(context, data);
    }
}
