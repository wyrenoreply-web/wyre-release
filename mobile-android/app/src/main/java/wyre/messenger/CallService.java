package wyre.messenger;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * Foreground service that keeps an active Wyre call alive:
 * - phoneCall|microphone|camera foreground type so Android 14 does not freeze
 *   or kill the process while the WebView is in the background / screen is off;
 * - partial wake lock + high-performance Wi-Fi lock so the CPU and radio stay
 *   awake for WebRTC;
 * - proximity screen-off wake lock for audio calls so the screen turns off at
 *   the ear without ending the call.
 */
public class CallService extends Service {

    public static final String ACTION_START = "wyre.messenger.call.START";
    public static final String ACTION_STOP = "wyre.messenger.call.STOP";
    public static final String EXTRA_VIDEO = "video";
    private static final String TAG = "WyreCall";

    private static volatile boolean active = false;

    private PowerManager.WakeLock wakeLock;
    private PowerManager.WakeLock proximityLock;
    private WifiManager.WifiLock wifiLock;
    private boolean videoCall = false;

    public static boolean isActive() {
        return active;
    }

    /** Starts or stops the foreground call service from the WebView bridge. */
    public static void setCallActive(Context context, boolean on, boolean video) {
        try {
            Intent intent = new Intent(context, CallService.class);
            intent.setAction(on ? ACTION_START : ACTION_STOP);
            intent.putExtra(EXTRA_VIDEO, video);
            if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Exception error) {
            Log.w(TAG, "call service request failed: " + error.getClass().getSimpleName());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopCall();
            return START_NOT_STICKY;
        }
        videoCall = intent != null && intent.getBooleanExtra(EXTRA_VIDEO, false);
        startCall();
        return START_STICKY;
    }

    private void startCall() {
        active = true;
        Notification notification = CallNotificationManager.buildOngoingNotification(this, videoCall);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                    if (videoCall) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                }
                startForeground(CallNotificationManager.ONGOING_NOTIFICATION_ID, notification, type);
            } else {
                startForeground(CallNotificationManager.ONGOING_NOTIFICATION_ID, notification);
            }
        } catch (Exception error) {
            // Android 14 can refuse microphone/camera FGS types when the app is
            // not in the foreground; fall back to the phoneCall type so the call
            // still keeps the process alive.
            Log.w(TAG, "foreground start with media types failed: " + error.getClass().getSimpleName());
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(CallNotificationManager.ONGOING_NOTIFICATION_ID, notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL);
                } else {
                    startForeground(CallNotificationManager.ONGOING_NOTIFICATION_ID, notification);
                }
            } catch (Exception inner) {
                Log.e(TAG, "foreground start failed: " + inner.getClass().getSimpleName());
            }
        }
        acquireLocks();
        Log.i(TAG, "call service started, video=" + videoCall);
    }

    private void acquireLocks() {
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (power != null) {
            try {
                if (wakeLock == null || !wakeLock.isHeld()) {
                    wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wyre:call");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire();
                }
                if (!videoCall && (proximityLock == null || !proximityLock.isHeld())) {
                    proximityLock = power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "wyre:proximity");
                    proximityLock.setReferenceCounted(false);
                    proximityLock.acquire();
                } else if (videoCall && proximityLock != null && proximityLock.isHeld()) {
                    proximityLock.release();
                }
            } catch (Exception error) {
                Log.w(TAG, "wake lock failed: " + error.getClass().getSimpleName());
            }
        }
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null && (wifiLock == null || !wifiLock.isHeld())) {
                wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "wyre:call-wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception error) {
            Log.w(TAG, "wifi lock failed: " + error.getClass().getSimpleName());
        }
    }

    private void releaseLocks() {
        try {
            if (proximityLock != null && proximityLock.isHeld()) proximityLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        proximityLock = null;
        wakeLock = null;
        wifiLock = null;
    }

    private void stopCall() {
        active = false;
        releaseLocks();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
        stopSelf();
        Log.i(TAG, "call service stopped");
    }

    @Override
    public void onDestroy() {
        active = false;
        releaseLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
