package dev.touchpad;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Display;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Keeps the desktop-mode settings applied and automatically opens the touchpad on the phone
 * screen (and the app launcher on the external monitor) whenever a monitor is connected.
 */
public class TouchpadService extends Service implements DisplayManager.DisplayListener {
    private static final String TAG = "TouchpadSvc";
    private static final String CHANNEL = "touchpad";
    private static final int NID = 1;

    private final Handler main = new Handler(Looper.getMainLooper());
    private DisplayManager dm;
    private int lastExtId = -1;
    private boolean settingsApplied = false;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        try {
            Notification n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_myplaces)
                    .setContentTitle("触控板服务")
                    .setContentText("连接外接显示器时自动启用触控板和桌面")
                    .setOngoing(true)
                    .build();
            startForeground(NID, n);
        } catch (Exception e) {
            Log.e(TAG, "startForeground failed", e);
        }
        dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        dm.registerDisplayListener(this, main);
        applySettingsAsync();
        refresh();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        refresh();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (dm != null) {
            try {
                dm.unregisterDisplayListener(this);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "触控板服务",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("自动触控板与桌面模式");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private int findExternalDisplayId() {
        if (dm == null) return -1;
        Display[] ds = dm.getDisplays();
        int fallback = -1;
        for (Display d : ds) {
            int id = d.getDisplayId();
            if (id == Display.DEFAULT_DISPLAY) continue;
            if (d.getState() != Display.STATE_ON) continue;
            if ((d.getFlags() & Display.FLAG_PRESENTATION) != 0) return id;
            if (fallback < 0) fallback = id;
        }
        return fallback;
    }

    private void refresh() {
        int extId = findExternalDisplayId();
        if (extId < 0) {
            if (lastExtId >= 0) {
                // restore immediately when the display is unplugged
            }
            restoreSavedSystemSettings();
            String saved = getSharedPreferences("touchpad", MODE_PRIVATE)
                    .getString("saved_nav_mode", null);
            if (saved != null) {
                getSharedPreferences("touchpad", MODE_PRIVATE).edit()
                        .remove("saved_nav_mode").commit();
                if (!"0".equals(saved)) {
                    final String v = saved;
                    Thread t = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            runSu("settings put secure navigation_mode " + v);
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                }
            }
            lastExtId = -1;
            return;
        }
        if (extId == lastExtId) return;
        lastExtId = extId;
        Log.i(TAG, "external display #" + extId + " connected, launching touchpad + desktop");
        final int id = extId;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runSu("input keyevent KEYCODE_WAKEUP"
                        + "; am start --display 0 --ez auto true --ei ext " + id
                        + " -n dev.touchpad/.TouchpadActivity"
                        + "; am start --display " + id + " --windowingMode 1 -n dev.touchpad/.DesktopActivity");
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** Fallback restore of pointer style / 识屏 exemption if the touchpad activity did not clean up. */
    private void restoreSavedSystemSettings() {
        final android.content.SharedPreferences sp = getSharedPreferences("touchpad", MODE_PRIVATE);
        if (!sp.getBoolean("system_patch_saved", false)) return;
        StringBuilder cmd = new StringBuilder();
        appendRestoreCmd(cmd, "system", "pointer_fill_style", sp.getString("orig_pointer_fill_style", null));
        appendRestoreCmd(cmd, "system", "pointer_stroke_style", sp.getString("orig_pointer_stroke_style", null));
        appendRestoreCmd(cmd, "system", "pointer_scale", sp.getString("orig_pointer_scale", null));
        appendRestoreCmd(cmd, "system", "close_direct_touch_class_name", sp.getString("orig_close_direct_touch_class_name", null));
        appendRestoreCmd(cmd, "system", "direct_service_field", sp.getString("orig_direct_service_field", null));
        appendRestoreCmd(cmd, "secure", "oplus_home_button_wake_up_ocr_enable", sp.getString("orig_ocr_button", null));
        appendRestoreCmd(cmd, "secure", "oplus_home_handle_wake_up_ocr_enable", sp.getString("orig_ocr_handle", null));
        sp.edit()
                .remove("orig_pointer_fill_style")
                .remove("orig_pointer_stroke_style")
                .remove("orig_pointer_scale")
                .remove("orig_close_direct_touch_class_name")
                .remove("orig_direct_service_field")
                .remove("orig_ocr_button")
                .remove("orig_ocr_handle")
                .remove("system_patch_saved")
                .commit();
        if (cmd.length() > 0) {
            final String c = cmd.toString();
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runSu(c);
                }
            });
            t.setDaemon(true);
            t.start();
        }
    }

    private static void appendRestoreCmd(StringBuilder cmd, String ns, String key, String value) {
        if (value == null) return;
        if (cmd.length() > 0) cmd.append("; ");
        if (value.isEmpty() || "null".equals(value)) {
            cmd.append("settings delete ").append(ns).append(' ').append(key);
        } else {
            cmd.append("settings put ").append(ns).append(' ').append(key).append(" '")
                    .append(value.replace("'", "'\\''")).append('\'');
        }
    }

    private void applySettingsAsync() {
        if (settingsApplied) return;
        settingsApplied = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runSu("settings put global force_desktop_mode_on_external_displays 1"
                        + "; settings put global enable_freeform_support 1"
                        + "; settings put global force_allow_on_external 1"
                        + "; settings put global force_resizable_activities 1"
                        + "; settings put secure mirror_built_in_display 0");
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void runSu(String cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            InputStream in = p.getInputStream();
            StringBuilder sb = new StringBuilder();
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) >= 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            p.waitFor();
            Log.i(TAG, "su done: " + sb);
        } catch (Exception e) {
            Log.e(TAG, "su failed: " + cmd, e);
        }
    }

    @Override
    public void onDisplayAdded(int displayId) {
        refresh();
    }

    @Override
    public void onDisplayRemoved(int displayId) {
        refresh();
    }

    @Override
    public void onDisplayChanged(int displayId) {
        refresh();
    }
}
