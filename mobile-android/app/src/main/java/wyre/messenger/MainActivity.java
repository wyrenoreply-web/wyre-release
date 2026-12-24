package wyre.messenger;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DownloadManager;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Wyre для Android — оболочка над веб-приложением мессенджера, аналог
 * Windows-приложения на Electron. Всё общение, звонки и вложения остаются
 * в WebView сайта Wyre; здесь только настройки подключения, разрешения
 * камеры/микрофона, биометрический замок приложения (через системный
 * экран блокировки), мост для фоновых push-уведомлений, загрузка файлов
 * и аккуратная обработка офлайна.
 */
public class MainActivity extends Activity {

    public static final String PREFS = "wyre";
    public static final String SERVER_URL = "https://wyre.us.ci";
    public static final String KEY_BIOMETRIC = "biometric_lock";
    /** Set once the user explicitly chose the lock state (migration marker). */
    public static final String KEY_BIOMETRIC_SET = "biometric_lock_set";
    public static final String KEY_ACTION_TOKEN = "push_action_token";
    public static final String KEY_FCM_TOKEN = "fcm_token";
    private static final int REQUEST_PERMS = 1;
    private static final int REQUEST_FILE = 2;
    private static final int REQUEST_UNLOCK_APP = 3;
    private static final int REQUEST_UNLOCK_JS = 4;
    /** Повторная блокировка после стольких миллисекунд в фоне. */
    private static final long LOCK_IDLE_MS = 60_000;

    private static volatile MainActivity instance;
    private static volatile boolean resumed = false;

    /** True when the WebView app is on screen and its socket is expected to be live. */
    public static boolean isWebAppVisible() {
        MainActivity current = instance;
        return current != null && resumed && current.pageLoaded && current.webView != null;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private float density = 1f;

    private FrameLayout root;
    private WebView webView;
    private LinearLayout errorOverlay;
    private String serverUrl;
    private ValueCallback<Uri[]> fileChooserCallback;
    private boolean doubleBackToExit = false;
    private long lastPausedAt = 0;
    private boolean appLockShown = false;
    private String pendingJsAuthCallback = null;
    private String pendingOpenChat = null;
    private String pendingOpenCall = null;
    private boolean pendingAcceptCall = false;
    private boolean pageLoaded = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        instance = this;
        density = getResources().getDisplayMetrics().density;
        serverUrl = SERVER_URL;
        CallNotificationManager.createChannels(this);
        migrateAppLockDefault();

        root = new FrameLayout(this);
        root.setBackgroundColor(getResources().getColor(R.color.wyre_bg));
        setContentView(root);

        requestCallPermissions();
        requestNotificationPermission();

        handleOpenIntent(getIntent());

        if (serverUrl.isEmpty()) {
            showSettingsScreen();
        } else {
            showWebView();
        }
        UpdateManager.schedule(this, handler);
    }

    /**
     * Older builds defaulted the native app lock to ON, so it engaged by itself
     * on the first launch after install/update. The lock is opt-in now: the
     * first start of this version resets the unset/old default to OFF once and
     * remembers that the user has not chosen it yet.
     */
    private void migrateAppLockDefault() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_BIOMETRIC_SET, false)) {
            prefs.edit()
                    .putBoolean(KEY_BIOMETRIC, false)
                    .putBoolean(KEY_BIOMETRIC_SET, true)
                    .apply();
        }
    }

    /** True when the URL belongs to the configured Wyre server origin (scheme, host, port). */
    private boolean isServerUrl(String url) {
        if (url == null || serverUrl == null || serverUrl.isEmpty()) return false;
        try {
            Uri target = Uri.parse(url);
            Uri server = Uri.parse(serverUrl);
            String targetScheme = target.getScheme();
            if (targetScheme == null || !targetScheme.equalsIgnoreCase(server.getScheme())) return false;
            String targetHost = target.getHost();
            String serverHost = server.getHost();
            if (targetHost == null || serverHost == null || !targetHost.equalsIgnoreCase(serverHost)) return false;
            return target.getPort() == server.getPort();
        } catch (Exception error) {
            return false;
        }
    }

    private void requestCallPermissions() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.CAMERA,
                    android.Manifest.permission.RECORD_AUDIO,
                    android.Manifest.permission.MODIFY_AUDIO_SETTINGS,
            }, REQUEST_PERMS);
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQUEST_PERMS);
        }
    }

    /** Deep link из уведомления: конкретный чат или экран входящего звонка. */
    private void handleOpenIntent(Intent intent) {
        if (intent == null) return;
        String chat = intent.getStringExtra("chat");
        String call = intent.getStringExtra("callId");
        if (chat != null && !chat.isEmpty()) pendingOpenChat = chat;
        boolean autoAccept = intent.getBooleanExtra("autoAccept", false);
        if (call != null && !call.isEmpty()) {
            pendingOpenCall = call;
            pendingAcceptCall = autoAccept;
            if (autoAccept) {
                // Answer tapped in the notification: drop the ring immediately;
                // the web client accepts the call right after loading.
                CallNotificationManager.cancelIncomingCall(this, call, "answered");
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleOpenIntent(intent);
        openPendingLink();
    }

    /** Открывает отложенную ссылку, как только WebView загрузил приложение. */
    private void openPendingLink() {
        if (webView == null) return;
        if (pendingOpenChat != null && !pendingOpenChat.isEmpty()) {
            String target = serverUrl + "/?chat=" + Uri.encode(pendingOpenChat);
            pendingOpenChat = null;
            pendingOpenCall = null;
            pendingAcceptCall = false;
            pageLoaded = false;
            webView.loadUrl(target);
        } else if (pendingOpenCall != null && !pendingOpenCall.isEmpty()) {
            if (!pageLoaded) return;
            String callId = pendingOpenCall;
            boolean accept = pendingAcceptCall;
            pendingOpenCall = null;
            pendingAcceptCall = false;
            // Экран звонка рисует само приложение из wyre.callState; для
            // принятия из уведомления дополнительно просим клиент принять звонок.
            evalJs("window.__wyreNativeCallIntent && window.__wyreNativeCallIntent("
                    + jsString(callId) + ", " + accept + ")");
        }
    }

    // --- Экран настроек -------------------------------------------------------

    private int dp(float value) {
        return Math.round(value * density);
    }

    private GradientDrawable accentButtonBackground() {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF8B5CF6, 0xFF2563EB});
        drawable.setCornerRadius(dp(12));
        return drawable;
    }

    private GradientDrawable fieldBackground() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(0xFF151927);
        drawable.setCornerRadius(dp(12));
        drawable.setStroke(Math.max(1, dp(1)), 0x26FFFFFF);
        return drawable;
    }

    private void showSettingsScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(getResources().getColor(R.color.wyre_bg));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(24), dp(48), dp(24), dp(24));
        scroll.addView(box, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView logo = new TextView(this);
        logo.setText("W");
        logo.setTextColor(Color.WHITE);
        logo.setTypeface(Typeface.DEFAULT_BOLD);
        logo.setTextSize(30);
        logo.setGravity(Gravity.CENTER);
        GradientDrawable logoBg = accentButtonBackground();
        logoBg.setCornerRadius(dp(20));
        logo.setBackground(logoBg);
        box.addView(logo, new LinearLayout.LayoutParams(dp(72), dp(72)));

        TextView title = new TextView(this);
        title.setText("Wyre");
        title.setTextColor(getResources().getColor(R.color.wyre_text));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(22);
        title.setPadding(0, dp(16), 0, 0);
        title.setGravity(Gravity.CENTER);
        box.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subtitle = new TextView(this);
        subtitle.setText("Приватный мессенджер для семьи");
        subtitle.setTextColor(getResources().getColor(R.color.wyre_muted));
        subtitle.setTextSize(13);
        subtitle.setPadding(0, dp(4), 0, dp(28));
        subtitle.setGravity(Gravity.CENTER);
        box.addView(subtitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView address = new TextView(this);
        address.setText("Сервер: " + SERVER_URL);
        address.setTextColor(getResources().getColor(R.color.wyre_muted));
        address.setTextSize(12);
        address.setPadding(0, dp(4), 0, dp(18));
        address.setGravity(Gravity.CENTER);
        box.addView(address, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        SharedPreferences prefsForSettings = getSharedPreferences(PREFS, MODE_PRIVATE);
        CheckBox biometric = new CheckBox(this);
        biometric.setText("Биометрический замок приложения (отпечаток, лицо или код блокировки)");
        biometric.setTextColor(getResources().getColor(R.color.wyre_muted));
        biometric.setTextSize(12);
        biometric.setChecked(prefsForSettings.getBoolean(KEY_BIOMETRIC, false));
        biometric.setPadding(0, dp(0), 0, dp(18));
        box.addView(biometric, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button save = new Button(this);
        save.setText("Сохранить и открыть");
        save.setTextColor(Color.WHITE);
        save.setTypeface(Typeface.DEFAULT_BOLD);
        save.setBackground(accentButtonBackground());
        save.setPadding(dp(16), dp(12), dp(16), dp(12));
        save.setOnClickListener(view -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_BIOMETRIC, biometric.isChecked())
                    .putBoolean(KEY_BIOMETRIC_SET, true)
                    .apply();
            requestCallPermissions();
            showWebView();
        });
        box.addView(save, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.removeAllViews();
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // --- WebView ---------------------------------------------------------------

    @SuppressLint("SetJavaScriptEnabled")
    private void showWebView() {
        root.removeAllViews();
        errorOverlay = null;

        if (webView == null) {
            webView = new WebView(this);
            webView.setBackgroundColor(getResources().getColor(R.color.wyre_bg));
            WebSettings settings = webView.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setDatabaseEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setSupportZoom(false);
            settings.setDisplayZoomControls(false);
            // The app only renders the remote Wyre origin: no local file access
            // and no mixed content. Content access stays on because attachments
            // picked in the system chooser arrive as content:// URIs.
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(true);
            settings.setAllowFileAccessFromFileURLs(false);
            settings.setAllowUniversalAccessFromFileURLs(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            // Remote debugging only in debug builds.
            android.webkit.WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
            CookieManager.getInstance().setAcceptCookie(true);

            // Service worker: офлайн-оболочка «как в последний раз» — та же,
            // что и в Windows-приложении (кэш запросов уже работает через
            // включённое DOM-хранилище).
            try {
                android.webkit.ServiceWorkerController swController = android.webkit.ServiceWorkerController.getInstance();
                android.webkit.ServiceWorkerWebSettings swSettings = swController.getServiceWorkerWebSettings();
                swSettings.setAllowFileAccess(false);
                swSettings.setAllowContentAccess(false);
            } catch (Exception ignored) {
                // На некоторых оболочках контроллер недоступен — офлайн-режим
                // тогда ограничивается кэшем запросов в localStorage.
            }

            // Мост для биометрии и фоновых push (см. src/lib/nativeShell.ts).
            // Safe only because navigation is restricted to the Wyre server
            // origin below: external pages open in the system browser and never
            // get window.WyreNative.
            webView.addJavascriptInterface(new WyreNativeBridge(), "WyreNative");

            webView.setWebViewClient(new WebViewClient() {
                @Override
                public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                    // Only the platform-trusted certificate is accepted.
                    handler.cancel();
                    Toast.makeText(MainActivity.this, "Сертификат сервера не является доверенным", Toast.LENGTH_LONG).show();
                }

                @SuppressWarnings("deprecation")
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, String url) {
                    if (url == null) return true;
                    // Only the Wyre server origin stays inside the WebView.
                    if (isServerUrl(url)) return false;
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        // External links open in the system browser: the bridge is
                        // never exposed to third-party pages.
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        } catch (Exception ignored) {
                        }
                        return true;
                    }
                    if (url.startsWith("about:") || url.startsWith("blob:") || url.startsWith("data:")) return false;
                    // External schemes (mailto:, tel:, intent:) go to the system.
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                    return true;
                }

                @Override
                public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                    pageLoaded = false;
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    pageLoaded = true;
                    openPendingLink();
                }

                @SuppressWarnings("deprecation")
                @Override
                public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                    // Показываем спокойный офлайн-экран только когда недоступен
                    // сам сервер Wyre, а не отдельный подресурс.
                    if (isServerUrl(failingUrl)
                            && (errorCode == ERROR_HOST_LOOKUP
                                || errorCode == ERROR_CONNECT
                                || errorCode == ERROR_TIMEOUT
                                || errorCode == ERROR_PROXY_AUTHENTICATION)) {
                        showErrorOverlay();
                    }
                }
            });

            webView.setWebChromeClient(new WebChromeClient() {
                @Override
                public void onPermissionRequest(final PermissionRequest request) {
                    // Камера и микрофон для звонков: сайт сам показывает свои
                    // экраны согласия, здесь только системная часть.
                    runOnUiThread(() -> {
                        for (String resource : request.getResources()) {
                            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)
                                    && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                request.deny();
                                return;
                            }
                            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)
                                    && checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                                request.deny();
                                return;
                            }
                        }
                        request.grant(request.getResources());
                    });
                }

                @Override
                public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                    if (fileChooserCallback != null) fileChooserCallback.onReceiveValue(null);
                    fileChooserCallback = callback;
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    try {
                        startActivityForResult(Intent.createChooser(intent, "Выбрать файл"), REQUEST_FILE);
                    } catch (Exception e) {
                        fileChooserCallback = null;
                        Toast.makeText(MainActivity.this, "Не удалось открыть выбор файла", Toast.LENGTH_SHORT).show();
                        return false;
                    }
                    return true;
                }
            });

            // Вложения скачиваются системным менеджером загрузок.
            webView.setDownloadListener(new DownloadListener() {
                @Override
                public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimeType, long contentLength) {
                    try {
                        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                        String cookie = CookieManager.getInstance().getCookie(url);
                        if (cookie != null) request.addRequestHeader("Cookie", cookie);
                        String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
                        request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                        DownloadManager manager = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                        manager.enqueue(request);
                        Toast.makeText(MainActivity.this, "Загрузка: " + name, Toast.LENGTH_SHORT).show();
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "Не удалось начать загрузку", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }

        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (webView.getUrl() == null || !isServerUrl(webView.getUrl())) {
            pageLoaded = false;
            webView.loadUrl(serverUrl);
        }
        openPendingLink();
    }

    private void evalJs(String script) {
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(script, null);
        });
    }

    private static String jsString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    /** Мост window.WyreNative: биометрия, токен действий, FCM-токен. */
    public class WyreNativeBridge {

        /** Системный экран блокировки доступен и замок приложения включён пользователем. */
        @android.webkit.JavascriptInterface
        public boolean biometricAvailable() {
            KeyguardManager keyguard = getSystemService(KeyguardManager.class);
            boolean enabled = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_BIOMETRIC, false);
            return enabled && keyguard != null && keyguard.isKeyguardSecure();
        }

        /** На устройстве настроен замок экрана (отпечаток/лицо/PIN). */
        @android.webkit.JavascriptInterface
        public boolean deviceLockAvailable() {
            KeyguardManager keyguard = getSystemService(KeyguardManager.class);
            return keyguard != null && keyguard.isKeyguardSecure();
        }

        /** Замок приложения Wyre включён (по умолчанию выключен). */
        @android.webkit.JavascriptInterface
        public boolean appLockEnabled() {
            return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_BIOMETRIC, false);
        }

        /** Включает/выключает замок приложения; возвращает фактическое состояние. */
        @android.webkit.JavascriptInterface
        public boolean setAppLockEnabled(boolean enabled) {
            if (enabled) {
                KeyguardManager keyguard = getSystemService(KeyguardManager.class);
                if (keyguard == null || !keyguard.isKeyguardSecure()) return false;
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putBoolean(KEY_BIOMETRIC, enabled)
                    .putBoolean(KEY_BIOMETRIC_SET, true)
                    .apply();
            return enabled;
        }

        /** Запускает/останавливает foreground-сервис активного звонка. */
        @android.webkit.JavascriptInterface
        public void setCallActive(final boolean active, final boolean video) {
            runOnUiThread(() -> CallService.setCallActive(MainActivity.this, active, video));
        }

        /** Убирает уведомление входящего звонка (ответ/отклонение внутри приложения). */
        @android.webkit.JavascriptInterface
        public void cancelCallNotification(final String callId) {
            runOnUiThread(() -> CallNotificationManager.cancelIncomingCall(MainActivity.this, callId == null ? "" : callId, "answered"));
        }

        /** Открывает экран «Проверка уведомлений». */
        @android.webkit.JavascriptInterface
        public void openNotificationCheck() {
            runOnUiThread(() -> startActivity(new Intent(MainActivity.this, NotificationCheckActivity.class)));
        }

        /** Показывает системное подтверждение блокировки устройства. */
        @android.webkit.JavascriptInterface
        public void authenticate(final String reason, final String callbackId) {
            if (!callbackId.matches("[A-Za-z0-9\\-]+")) return;
            runOnUiThread(() -> {
                KeyguardManager keyguard = getSystemService(KeyguardManager.class);
                if (keyguard == null || !keyguard.isKeyguardSecure()) {
                    evalJs("window.__wyreNativeResult && window.__wyreNativeResult(" + jsString(callbackId) + ", false)");
                    return;
                }
                try {
                    pendingJsAuthCallback = callbackId;
                    startActivityForResult(
                            keyguard.createConfirmDeviceCredentialIntent(reason, "Подтвердите действие"),
                            REQUEST_UNLOCK_JS);
                } catch (Exception e) {
                    pendingJsAuthCallback = null;
                    evalJs("window.__wyreNativeResult && window.__wyreNativeResult(" + jsString(callbackId) + ", false)");
                }
            });
        }

        /** Веб-приложение передаёт токен кнопок уведомлений. */
        @android.webkit.JavascriptInterface
        public void setPushActionToken(String token) {
            if (token == null || token.isEmpty()) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_ACTION_TOKEN, token).apply();
        }

        /** Отдаёт веб-приложению актуальный FCM-токен для регистрации на сервере. */
        @android.webkit.JavascriptInterface
        public void requestFcmToken() {
            final String cached = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_FCM_TOKEN, "");
            try {
                // Always ask Firebase for the current token: a token cached by
                // an older app version may already be dead (UNREGISTERED), and
                // registering it again would loop forever.
                com.google.firebase.messaging.FirebaseMessaging.getInstance().getToken()
                        .addOnSuccessListener(token -> {
                            if (token == null || token.isEmpty()) return;
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_FCM_TOKEN, token).apply();
                            evalJs("window.__wyreFcmToken && window.__wyreFcmToken(" + jsString(token) + ")");
                        })
                        .addOnFailureListener(error -> {
                            if (cached.isEmpty()) return;
                            evalJs("window.__wyreFcmToken && window.__wyreFcmToken(" + jsString(cached) + ")");
                        });
            } catch (Exception error) {
                // Firebase не настроен (нет google-services.json) — фоновый
                // push остаётся недоступен, это честное ограничение.
                if (!cached.isEmpty()) {
                    evalJs("window.__wyreFcmToken && window.__wyreFcmToken(" + jsString(cached) + ")");
                }
            }
        }
    }

    // --- Биометрический замок приложения ---------------------------------------

    private void lockAppIfDue() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_BIOMETRIC, false)) return;
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard == null || !keyguard.isKeyguardSecure()) return;
        // Only re-lock after the app actually spent time in the background:
        // the first launch after install/update must never ask for a fingerprint.
        if (lastPausedAt == 0) return;
        if (System.currentTimeMillis() - lastPausedAt < LOCK_IDLE_MS) return;
        if (appLockShown) return;
        appLockShown = true;
        try {
            startActivityForResult(
                    keyguard.createConfirmDeviceCredentialIntent("Wyre заблокировано", "Подтвердите, что это вы"),
                    REQUEST_UNLOCK_APP);
        } catch (Exception e) {
            appLockShown = false;
        }
    }

    /** Спокойный офлайн-экран вместо системной ошибки: повтор или настройки. */
    private void showErrorOverlay() {
        if (errorOverlay != null || webView == null) return;
        errorOverlay = new LinearLayout(this);
        errorOverlay.setOrientation(LinearLayout.VERTICAL);
        errorOverlay.setGravity(Gravity.CENTER);
        errorOverlay.setBackgroundColor(0xF20B0C12);
        errorOverlay.setPadding(dp(24), 0, dp(24), 0);

        TextView logo = new TextView(this);
        logo.setText("W");
        logo.setTextColor(Color.WHITE);
        logo.setTypeface(Typeface.DEFAULT_BOLD);
        logo.setTextSize(26);
        logo.setGravity(Gravity.CENTER);
        GradientDrawable logoBg = accentButtonBackground();
        logoBg.setCornerRadius(dp(18));
        logo.setBackground(logoBg);
        errorOverlay.addView(logo, new LinearLayout.LayoutParams(dp(64), dp(64)));

        TextView text = new TextView(this);
        text.setText("Wyre");
        text.setTextColor(getResources().getColor(R.color.wyre_text));
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextSize(18);
        text.setGravity(Gravity.CENTER);
        text.setPadding(0, dp(14), 0, dp(4));
        errorOverlay.addView(text, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hint = new TextView(this);
        hint.setText("Ждём соединение с сервером");
        hint.setTextColor(getResources().getColor(R.color.wyre_muted));
        hint.setTextSize(13);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 0, 0, dp(24));
        errorOverlay.addView(hint, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button retry = new Button(this);
        retry.setText("Повторить");
        retry.setTextColor(Color.WHITE);
        retry.setTypeface(Typeface.DEFAULT_BOLD);
        retry.setBackground(accentButtonBackground());
        retry.setPadding(dp(18), dp(10), dp(18), dp(10));
        retry.setOnClickListener(view -> {
            root.removeView(errorOverlay);
            errorOverlay = null;
            webView.reload();
        });
        errorOverlay.addView(retry, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button settings = new Button(this);
        settings.setText("Настройки подключения");
        settings.setTextColor(getResources().getColor(R.color.wyre_muted));
        settings.setBackground(null);
        settings.setTextSize(12);
        settings.setOnClickListener(view -> showSettingsScreen());
        errorOverlay.addView(settings, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(errorOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // --- Прочее -----------------------------------------------------------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_FILE && fileChooserCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                results = new Uri[]{data.getData()};
            }
            fileChooserCallback.onReceiveValue(results);
            fileChooserCallback = null;
            return;
        }
        if (requestCode == REQUEST_UNLOCK_APP) {
            if (resultCode == RESULT_OK) {
                appLockShown = false;
                lastPausedAt = 0;
            } else {
                // Отказались подтверждать — прячем приложение, данные остаются
                // под замком до следующего открытия.
                appLockShown = false;
                lastPausedAt = System.currentTimeMillis();
                moveTaskToBack(true);
            }
            return;
        }
        if (requestCode == REQUEST_UNLOCK_JS) {
            String callbackId = pendingJsAuthCallback;
            pendingJsAuthCallback = null;
            if (callbackId != null) {
                boolean ok = resultCode == RESULT_OK;
                evalJs("window.__wyreNativeResult && window.__wyreNativeResult(" + jsString(callbackId) + ", " + ok + ")");
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        if (doubleBackToExit) {
            super.onBackPressed();
            return;
        }
        doubleBackToExit = true;
        Toast.makeText(this, "Нажмите «Назад» ещё раз, чтобы выйти", Toast.LENGTH_SHORT).show();
        handler.postDelayed(() -> doubleBackToExit = false, 2000);
    }

    @Override
    protected void onPause() {
        resumed = false;
        lastPausedAt = System.currentTimeMillis();
        // The WebView is deliberately NOT paused: JS timers, the Socket.IO
        // connection and WebRTC must keep running while the app is minimized,
        // the screen is off or the activity is only paused by a call screen.
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (webView != null) webView.onResume();
        lockAppIfDue();
        if (webView != null && pageLoaded) {
            evalJs("window.__wyreNativeResume && window.__wyreNativeResume()");
        }
    }

    @Override
    protected void onDestroy() {
        if (instance == this) instance = null;
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
