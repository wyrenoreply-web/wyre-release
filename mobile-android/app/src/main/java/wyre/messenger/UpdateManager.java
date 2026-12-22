package wyre.messenger;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Self-hosted APK updates: GET <server>/updates/android/latest.json, compare
 * versionCode with BuildConfig.VERSION_CODE, download into app-private storage,
 * verify SHA-256 and hand the file to the system installer via FileProvider.
 *
 * The manifest format: { versionName, versionCode, url, sha256, size,
 * mandatory, notes }. `url` is absolute or relative to /updates/android/.
 */
final class UpdateManager {
    private static final long CHECK_INTERVAL_MS = 12L * 60 * 60 * 1000;
    private static int lastPromptedVersionCode = -1;
    private static boolean busy = false;

    private UpdateManager() {}

    /** First check shortly after start, then every 12 hours while the activity lives. */
    static void schedule(final Activity activity, final Handler handler) {
        final Runnable check = new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                checkAndPrompt(activity);
                handler.postDelayed(this, CHECK_INTERVAL_MS);
            }
        };
        handler.postDelayed(check, 1500);
    }

    static void checkAndPrompt(final Activity activity) {
        final SharedPreferences prefs = activity.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        final String serverUrl = prefs.getString(MainActivity.KEY_SERVER, "");
        final boolean trustSsl = prefs.getBoolean(MainActivity.KEY_TRUST_SSL, false);
        if (serverUrl.isEmpty() || busy) return;
        new Thread(() -> {
            try {
                UpdateInfo info = fetch(serverUrl, trustSsl);
                if (info == null) return;
                if (info.versionCode <= BuildConfig.VERSION_CODE) return;
                if (info.versionCode == lastPromptedVersionCode) return;
                lastPromptedVersionCode = info.versionCode;
                activity.runOnUiThread(() -> prompt(activity, serverUrl, trustSsl, info));
            } catch (Exception ignored) {
                // Offline or malformed manifest: the next scheduled check will retry.
            }
        }, "wyre-update-check").start();
    }

    private static final class UpdateInfo {
        String versionName = "";
        int versionCode = 0;
        String url = "";
        String sha256 = "";
        long size = 0;
        boolean mandatory = false;
        String notes = "";
    }

    private static UpdateInfo fetch(String serverUrl, boolean trustSsl) throws Exception {
        String manifestUrl = serverUrl.replaceAll("/+$", "") + "/updates/android/latest.json";
        HttpURLConnection connection = Tls.open(manifestUrl, serverUrl, trustSsl);
        try {
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Accept", "application/json");
            if (connection.getResponseCode() != 200) return null;
            String body = readAll(connection.getInputStream());
            JSONObject json = new JSONObject(body);
            UpdateInfo info = new UpdateInfo();
            info.versionName = json.optString("versionName", "");
            info.versionCode = json.optInt("versionCode", 0);
            info.url = json.optString("url", "");
            info.sha256 = json.optString("sha256", "").toLowerCase(Locale.ROOT);
            info.size = json.optLong("size", 0);
            info.mandatory = json.optBoolean("mandatory", false);
            info.notes = json.optString("notes", "");
            if (info.versionCode <= 0 || info.url.isEmpty() || info.sha256.isEmpty()) return null;
            return info;
        } finally {
            connection.disconnect();
        }
    }

    private static void prompt(final Activity activity, final String serverUrl, final boolean trustSsl, final UpdateInfo info) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("Доступно обновление Wyre " + info.versionName);
        String question = "Установить новую версию приложения?";
        builder.setMessage(info.notes.isEmpty() ? question : info.notes + "\n\n" + question);
        builder.setPositiveButton("Обновить", (dialog, which) -> downloadAndInstall(activity, serverUrl, trustSsl, info));
        if (!info.mandatory) {
            builder.setNegativeButton("Позже", (dialog, which) -> lastPromptedVersionCode = -1);
        }
        builder.setCancelable(!info.mandatory);
        builder.show();
    }

    private static void downloadAndInstall(final Activity activity, final String serverUrl, final boolean trustSsl, final UpdateInfo info) {
        if (busy) return;
        busy = true;
        final ProgressDialog progress = new ProgressDialog(activity);
        progress.setTitle("Загрузка обновления");
        progress.setMessage("Wyre " + info.versionName);
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(100);
        progress.setCancelable(false);
        progress.show();
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            File part = null;
            try {
                File dir = new File(activity.getFilesDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Нет каталога обновлений");
                File apk = new File(dir, "update.apk");
                part = new File(dir, "update.apk.part");
                if (part.exists()) part.delete();
                String apkUrl = resolveApkUrl(serverUrl, info.url);
                HttpURLConnection connection = Tls.open(apkUrl, serverUrl, trustSsl);
                try {
                    connection.setRequestMethod("GET");
                    int code = connection.getResponseCode();
                    if (code != 200) throw new IllegalStateException("HTTP " + code);
                    long total = info.size > 0 ? info.size : connection.getContentLength();
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    long downloaded = 0;
                    int lastPercent = -1;
                    try (InputStream input = connection.getInputStream(); OutputStream output = new FileOutputStream(part)) {
                        byte[] buffer = new byte[16 * 1024];
                        int read;
                        while ((read = input.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                            digest.update(buffer, 0, read);
                            downloaded += read;
                            if (total > 0) {
                                int percent = (int) Math.min(100, downloaded * 100 / total);
                                if (percent != lastPercent) {
                                    lastPercent = percent;
                                    ui.post(() -> {
                                        if (progress.isShowing()) progress.setProgress(percent);
                                    });
                                }
                            }
                        }
                    }
                    String sha = toHex(digest.digest());
                    if (!sha.equalsIgnoreCase(info.sha256)) throw new IllegalStateException("Контрольная сумма не совпадает");
                    if (info.size > 0 && downloaded != info.size) throw new IllegalStateException("Размер файла не совпадает");
                    if (apk.exists()) apk.delete();
                    if (!part.renameTo(apk)) throw new IllegalStateException("Не удалось сохранить обновление");
                    part = null;
                    final File ready = apk;
                    ui.post(() -> {
                        dismiss(progress);
                        busy = false;
                        install(activity, ready);
                    });
                } finally {
                    connection.disconnect();
                }
            } catch (Exception error) {
                if (part != null && part.exists()) part.delete();
                ui.post(() -> {
                    dismiss(progress);
                    busy = false;
                    Toast.makeText(activity, "Не удалось скачать обновление", Toast.LENGTH_LONG).show();
                });
            }
        }, "wyre-update-download").start();
    }

    private static void install(Activity activity, File apk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(activity, "Разрешите установку обновлений из этого приложения", Toast.LENGTH_LONG).show();
            try {
                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.getPackageName()));
                settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(settings);
            } catch (Exception ignored) {
                // The system settings screen is unavailable on some ROMs.
            }
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception error) {
            Toast.makeText(activity, "Не удалось запустить установку обновления", Toast.LENGTH_LONG).show();
        }
    }

    private static String resolveApkUrl(String serverUrl, String url) {
        String base = serverUrl.replaceAll("/+$", "");
        if (url.startsWith("http://") || url.startsWith("https://")) return url;
        if (url.startsWith("/")) return base + url;
        return base + "/updates/android/" + url;
    }

    private static String readAll(InputStream input) throws Exception {
        try (InputStream stream = input; java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = stream.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toString("UTF-8");
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) builder.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return builder.toString();
    }

    private static void dismiss(ProgressDialog dialog) {
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (Exception ignored) {
            // Activity already gone.
        }
    }
}
