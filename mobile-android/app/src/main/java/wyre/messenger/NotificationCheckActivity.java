package wyre.messenger;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * "Проверка уведомлений": shows the permissions that decide whether pushes
 * arrive with the app closed / screen off, with buttons to the system battery,
 * autostart and full-screen-intent settings, plus test notifications.
 */
public class NotificationCheckActivity extends Activity {

    private static final int REQUEST_NOTIFICATIONS = 21;
    private LinearLayout statusBox;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatuses();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable cardBackground() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(0xFF151927);
        drawable.setCornerRadius(dp(16));
        drawable.setStroke(Math.max(1, dp(1)), 0x26FFFFFF);
        return drawable;
    }

    private GradientDrawable accentBackground() {
        GradientDrawable drawable = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF8B5CF6, 0xFF2563EB});
        drawable.setCornerRadius(dp(12));
        return drawable;
    }

    private ViewGroup buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(getResources().getColor(R.color.wyre_bg));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(36), dp(20), dp(28));
        scroll.addView(box, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Проверка уведомлений");
        title.setTextColor(getResources().getColor(R.color.wyre_text));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(22);
        box.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Чтобы звонки и сообщения приходили при закрытом приложении, выключенном экране и после перезагрузки, разрешите всё перечисленное ниже.");
        hint.setTextColor(getResources().getColor(R.color.wyre_muted));
        hint.setTextSize(13);
        hint.setPadding(0, dp(8), 0, dp(16));
        box.addView(hint);

        statusBox = new LinearLayout(this);
        statusBox.setOrientation(LinearLayout.VERTICAL);
        statusBox.setBackground(cardBackground());
        statusBox.setPadding(dp(16), dp(14), dp(16), dp(14));
        box.addView(statusBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addButton(box, "Разрешить уведомления", () -> {
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
            } else {
                openAppNotificationSettings();
            }
        });
        if (Build.VERSION.SDK_INT >= 34) {
            addButton(box, "Полноэкранные уведомления (звонок на заблокированном экране)", () -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception error) {
                    openAppDetails();
                }
            });
        }
        addButton(box, "Настройки батареи (разрешить работу в фоне)", this::openBatterySettings);
        addButton(box, "Автозапуск (MIUI / EMUI / ColorOS / Funtouch)", this::openAutostartSettings);

        TextView testTitle = new TextView(this);
        testTitle.setText("Проверка");
        testTitle.setTextColor(getResources().getColor(R.color.wyre_text));
        testTitle.setTypeface(Typeface.DEFAULT_BOLD);
        testTitle.setTextSize(15);
        testTitle.setPadding(0, dp(22), 0, dp(8));
        box.addView(testTitle);

        addButton(box, "Тестовое уведомление о сообщении", () -> {
            CallNotificationManager.showTestMessage(this);
            Toast.makeText(this, "Отправлено тестовое уведомление", Toast.LENGTH_SHORT).show();
        });
        addButton(box, "Тестовый входящий звонок", () -> {
            CallNotificationManager.showTestCall(this);
            Toast.makeText(this, "Звонок прозвонит и закроется сам", Toast.LENGTH_SHORT).show();
        });

        Button back = new Button(this);
        back.setText("Назад");
        back.setTextColor(getResources().getColor(R.color.wyre_muted));
        back.setBackground(null);
        back.setOnClickListener(view -> finish());
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backParams.topMargin = dp(16);
        box.addView(back, backParams);

        return scroll;
    }

    private void addButton(LinearLayout parent, String label, Runnable onClick) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(Color.WHITE);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setBackground(accentBackground());
        button.setPadding(dp(14), dp(12), dp(14), dp(12));
        button.setOnClickListener(view -> onClick.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(10);
        parent.addView(button, params);
    }

    private void refreshStatuses() {
        if (statusBox == null) return;
        statusBox.removeAllViews();
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        boolean notifications = manager == null || manager.areNotificationsEnabled();
        boolean fullScreen = true;
        if (Build.VERSION.SDK_INT >= 34 && manager != null) fullScreen = manager.canUseFullScreenIntent();
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean battery = power != null && power.isIgnoringBatteryOptimizations(getPackageName());
        boolean channels = manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && manager.getNotificationChannel(CallNotificationManager.CHANNEL_CALLS) != null;

        addStatus("Уведомления приложения", notifications);
        if (Build.VERSION.SDK_INT >= 34) addStatus("Полноэкранный экран звонка", fullScreen);
        addStatus("Батарея: ограничения сняты", battery);
        addStatus("Каналы звонков и сообщений созданы", channels);
    }

    private void addStatus(String label, boolean ok) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(4), 0, dp(4));
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(getResources().getColor(R.color.wyre_text));
        name.setTextSize(13);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView state = new TextView(this);
        state.setText(ok ? "ОК" : "Нужно разрешить");
        state.setTextColor(ok ? 0xFF34D399 : 0xFFFBBF24);
        state.setTextSize(13);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(state);
        statusBox.addView(row);
    }

    private void openAppNotificationSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(intent);
        } catch (Exception error) {
            openAppDetails();
        }
    }

    private void openAppDetails() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception error) {
            Toast.makeText(this, "Не удалось открыть настройки", Toast.LENGTH_SHORT).show();
        }
    }

    private void openBatterySettings() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (power != null && !power.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                    return;
                }
            }
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception error) {
            openAppDetails();
        }
    }

    private void openAutostartSettings() {
        // OEM autostart managers are not part of the public SDK; try the known
        // components and fall back to the app details screen.
        String[][] candidates = new String[][]{
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"},
                {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
        };
        for (String[] candidate : candidates) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(candidate[0], candidate[1]));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (intent.resolveActivity(getPackageManager()) != null) {
                    startActivity(intent);
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        Toast.makeText(this, "Откройте «Автозапуск» в настройках приложения", Toast.LENGTH_LONG).show();
        openAppDetails();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_NOTIFICATIONS) refreshStatuses();
    }
}
