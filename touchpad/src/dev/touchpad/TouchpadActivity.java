package dev.touchpad;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Full-screen touchpad that drives a virtual mouse on a connected external display.
 * When a monitor is connected the phone screen is pure black (no UI).
 *
 * One-hand gestures:
 *   center: move pointer, tap = left click, double-tap + drag = drag
 *   left edge: swipe up/down = vertical scroll, tap = Back
 *   right edge: swipe up/down = vertical scroll, tap = Desktop
 *   bottom edge: swipe left/right = horizontal scroll (video seek)
 *   two fingers: scroll / tap = right click
 *   three fingers tap = Desktop, four fingers tap = Back, three fingers hold = exit touchpad
 */
public class TouchpadActivity extends Activity implements DisplayManager.DisplayListener, PadCallbacks {
    private static final String TAG = "Touchpad";
    private static final String PREFS = "touchpad";
    private static final String PREF_SAVED_NAV = "saved_nav_mode";

    private final Pointer pointer = new Pointer();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    private PadView pad;
    private TextView statusView;
    private TextView sensView;
    private LinearLayout bottomBar;
    private DisplayManager dm;
    private float sensitivity = 1.3f;
    private int externalDisplayId = -1;
    private int connectGeneration = 0;
    private boolean autoStarted = false;
    private boolean blackout = false;
    private boolean navSwitched = false;
    private String savedNavMode = null;
    private boolean systemSettingsApplied = false;
    private static final String PREF_PATCH_SAVED = "system_patch_saved";

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        sensitivity = sp.getFloat("sensitivity", 1.3f);
        autoStarted = getIntent() != null && getIntent().getBooleanExtra("auto", false);

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        try {
            startForegroundService(new Intent(this, TouchpadService.class));
        } catch (Exception ignored) {
        }

        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        pad = new PadView(this, pointer, this);
        root.addView(pad, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        statusView = new TextView(this);
        statusView.setTextColor(0xB3FFFFFF);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setGravity(Gravity.CENTER_HORIZONTAL);
        statusView.setPadding(dp(16), dp(18), dp(16), dp(8));
        root.addView(statusView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER);
        bottomBar.setPadding(dp(8), dp(8), dp(8), dp(22));
        bottomBar.setBackgroundColor(0xCC0E1116);

        barButton(bottomBar, "－", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSensitivity(sensitivity - 0.1f);
            }
        });
        sensView = barButton(bottomBar, "1.3x", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSensitivity(1.3f);
            }
        });
        barButton(bottomBar, "＋", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSensitivity(sensitivity + 0.1f);
            }
        });
        barButton(bottomBar, "重连", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pointer.stop();
                externalDisplayId = -1;
                refresh();
            }
        });
        barButton(bottomBar, "退出", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM;
        root.addView(bottomBar, blp);

        setContentView(root);

        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        }

        // Ask the system not to steal edge swipes as navigation gestures.
        if (Build.VERSION.SDK_INT >= 29) {
            root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    List<Rect> rects = new ArrayList<>();
                    rects.add(new Rect(0, 0, v.getWidth(), v.getHeight()));
                    v.setSystemGestureExclusionRects(rects);
                }
            });
        }

        updateSensLabel();
        pad.sensitivity = sensitivity;

        dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
    }

    private TextView barButton(LinearLayout bar, String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(0xFFE6EDF3);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1E242C);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), 0x33FFFFFF);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(6), 0, dp(6), 0);
        bar.addView(b, lp);
        b.setOnClickListener(l);
        return b;
    }

    private void setSensitivity(float v) {
        sensitivity = Math.max(0.4f, Math.min(3.0f, Math.round(v * 10f) / 10f));
        pad.sensitivity = sensitivity;
        updateSensLabel();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putFloat("sensitivity", sensitivity).apply();
    }

    private void updateSensLabel() {
        sensView.setText(String.format(java.util.Locale.US, "%.1fx", sensitivity));
    }

    private void setStatus(String text) {
        if (statusView != null) statusView.setText(text);
    }

    /** Black (screen-off-like) touchpad UI while a monitor is connected; controls only in manual mode. */
    private void applyUiMode() {
        if (blackout) {
            if (statusView != null) statusView.setVisibility(View.GONE);
            if (bottomBar != null) bottomBar.setVisibility(View.GONE);
            if (pad != null) {
                pad.blackout = true;
                pad.invalidate();
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = 0.0f;
            getWindow().setAttributes(lp);
            switchNavToButtons();
            applyTouchpadSystemSettings();
        } else {
            if (statusView != null) statusView.setVisibility(View.VISIBLE);
            if (bottomBar != null) bottomBar.setVisibility(View.VISIBLE);
            if (pad != null) {
                pad.blackout = false;
                pad.invalidate();
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            getWindow().setAttributes(lp);
        }
    }

    // ---- display detection & pointer binding ----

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
        int did = findExternalDisplayId();
        if (did < 0) {
            externalDisplayId = -1;
            blackout = false;
            restoreNavMode();
            restoreTouchpadSystemSettings();
            applyUiMode();
            pointer.stop();
            if (autoStarted) {
                finish();
                return;
            }
            setStatus("未检测到外接显示器\n请用 USB-C 连接显示器后点“重连”");
            return;
        }
        blackout = true;
        applyUiMode();
        if (externalDisplayId == did && pointer.isRunning()) {
            return;
        }
        connectTo(did);
    }

    private void connectTo(final int did) {
        final int gen;
        synchronized (lock) {
            gen = ++connectGeneration;
        }
        externalDisplayId = did;
        final String apk = getPackageCodePath();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = pointer.isRunning() || pointer.start(apk);
                if (ok) {
                    try {
                        Thread.sleep(1200);
                    } catch (InterruptedException ignored) {
                    }
                }
                String result = ok ? bindToDisplay(did) : "ERR pointer not started";
                synchronized (lock) {
                    if (gen != connectGeneration) return;
                }
                if (!ok) {
                    Log.e(TAG, "pointer not started (su denied?)");
                } else if (result == null || !result.contains("BOUND")) {
                    Log.e(TAG, "bind failed: " + result);
                } else {
                    String pos = displayPosition(did);
                    int w = 1920, h = 1200;
                    try {
                        Display d = dm.getDisplay(did);
                        if (d != null && d.getMode() != null) {
                            w = d.getMode().getPhysicalWidth();
                            h = d.getMode().getPhysicalHeight();
                        }
                    } catch (Exception ignored) {
                    }
                    if (w <= 0 || h <= 0) {
                        w = 1920;
                        h = 1200;
                    }
                    boolean calibrated = pointer.calibrate(did, w, h, pos);
                    if (!calibrated) {
                        Log.w(TAG, "calibration failed, using legacy pointer positioning");
                        pushPointerToExternalLegacy(did, pos, w, h);
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** Reads the physical position of the external display (right/left/top/bottom). */
    private String displayPosition(int displayId) {
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c",
                    "dumpsys display | grep -o 'Display {id=[^}]*}'");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = readStream(p.getInputStream());
            p.waitFor();
            Matcher m = Pattern.compile("id=(\\d+)[^}]*position=(\\w+)").matcher(out);
            while (m.find()) {
                if (Integer.parseInt(m.group(1)) == displayId) return m.group(2);
            }
        } catch (Exception e) {
            Log.e(TAG, "displayPosition failed", e);
        }
        return "right";
    }

    /** Fallback positioning used only when the cursor feedback helper is unavailable. */
    private void pushPointerToExternalLegacy(int displayId, String pos, int w, int h) {
        Log.i(TAG, "external display position: " + pos + " size=" + w + "x" + h);
        int initX, initY;
        try {
            if ("left".equals(pos)) {
                pointer.move(0, -4000);
                Thread.sleep(40);
                pointer.move(-4000, 0);
                Thread.sleep(40);
                pointer.move(600, 400);
                initX = 600;
                initY = 400;
            } else if ("top".equals(pos)) {
                pointer.move(-4000, 0);
                Thread.sleep(40);
                pointer.move(0, -4000);
                Thread.sleep(40);
                pointer.move(400, 600);
                initX = 400;
                initY = 600;
            } else if ("bottom".equals(pos)) {
                pointer.move(-4000, 0);
                Thread.sleep(40);
                pointer.move(0, 4000);
                Thread.sleep(40);
                pointer.move(400, -600);
                initX = 400;
                initY = h - 601;
            } else {
                pointer.move(0, -4000);
                Thread.sleep(40);
                pointer.move(4000, 0);
                Thread.sleep(40);
                pointer.move(-600, 400);
                initX = w - 601;
                initY = 400;
            }
            pointer.setCursorBounds(displayId, w, h, initX, initY);
        } catch (InterruptedException ignored) {
        }
    }

    private static String readStream(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private void switchNavToButtons() {
        if (navSwitched) return;
        navSwitched = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String cur = runSuCapture("settings get secure navigation_mode").trim();
                    if (cur.isEmpty() || "null".equals(cur)) cur = "2";
                    savedNavMode = cur;
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(PREF_SAVED_NAV, cur).apply();
                    if (!"0".equals(cur)) {
                        runSuCapture("settings put secure navigation_mode 0");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "switchNavToButtons failed", e);
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void restoreNavMode() {
        String v = savedNavMode;
        if (v == null) {
            v = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_SAVED_NAV, null);
        }
        savedNavMode = null;
        navSwitched = false;
        if (v != null) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(PREF_SAVED_NAV).apply();
            if (!"0".equals(v)) {
                runSuAsync("settings put secure navigation_mode " + v);
            }
        }
    }

    /**
     * While the touchpad is active:
     *  - make the mouse pointer black with a white outline and slightly larger, so it is easy to find;
     *  - make ColorOS 识屏 (ColorDirectService) ignore long presses on this activity, so long holds on
     *    the touchpad never open 小布识屏 and interrupt the pointer.
     * All original values are saved and restored when the touchpad stops.
     */
    private void applyTouchpadSystemSettings() {
        if (systemSettingsApplied) return;
        systemSettingsApplied = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
                    if (!sp.getBoolean(PREF_PATCH_SAVED, false)) {
                        String fill = runSuCapture("settings get system pointer_fill_style").trim();
                        String stroke = runSuCapture("settings get system pointer_stroke_style").trim();
                        String scale = runSuCapture("settings get system pointer_scale").trim();
                        String closeDirect = runSuCapture("settings get system close_direct_touch_class_name").trim();
                        String directField = runSuCapture("settings get system direct_service_field").trim();
                        String ocrBtn = runSuCapture("settings get secure oplus_home_button_wake_up_ocr_enable").trim();
                        String ocrHandle = runSuCapture("settings get secure oplus_home_handle_wake_up_ocr_enable").trim();
                        sp.edit()
                                .putString("orig_pointer_fill_style", fill)
                                .putString("orig_pointer_stroke_style", stroke)
                                .putString("orig_pointer_scale", scale)
                                .putString("orig_close_direct_touch_class_name", closeDirect)
                                .putString("orig_direct_service_field", directField)
                                .putString("orig_ocr_button", ocrBtn)
                                .putString("orig_ocr_handle", ocrHandle)
                                .putBoolean(PREF_PATCH_SAVED, true)
                                .commit();
                    }
                    // pointer_fill_style: 0 = black; pointer_stroke_style: 0 = white outline
                    // close_direct_touch_class_name: exempt this activity from ColorOS 识屏 long-press
                    // direct_service_field: 0 = turn off 识屏 service while touchpad is active
                    runSuCapture("settings put system pointer_fill_style 0"
                            + "; settings put system pointer_stroke_style 0"
                            + "; settings put system pointer_scale 1.5"
                            + "; settings put system close_direct_touch_class_name dev.touchpad.TouchpadActivity"
                            + "; settings put system direct_service_field 0"
                            + "; settings put secure oplus_home_button_wake_up_ocr_enable 0"
                            + "; settings put secure oplus_home_handle_wake_up_ocr_enable 0");
                } catch (Exception e) {
                    Log.e(TAG, "applyTouchpadSystemSettings failed", e);
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void restoreTouchpadSystemSettings() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!sp.getBoolean(PREF_PATCH_SAVED, false)) {
            systemSettingsApplied = false;
            return;
        }
        StringBuilder cmd = new StringBuilder();
        appendRestore(cmd, "system", "pointer_fill_style", sp.getString("orig_pointer_fill_style", null));
        appendRestore(cmd, "system", "pointer_stroke_style", sp.getString("orig_pointer_stroke_style", null));
        appendRestore(cmd, "system", "pointer_scale", sp.getString("orig_pointer_scale", null));
        appendRestore(cmd, "system", "close_direct_touch_class_name", sp.getString("orig_close_direct_touch_class_name", null));
        appendRestore(cmd, "system", "direct_service_field", sp.getString("orig_direct_service_field", null));
        appendRestore(cmd, "secure", "oplus_home_button_wake_up_ocr_enable", sp.getString("orig_ocr_button", null));
        appendRestore(cmd, "secure", "oplus_home_handle_wake_up_ocr_enable", sp.getString("orig_ocr_handle", null));
        sp.edit()
                .remove("orig_pointer_fill_style")
                .remove("orig_pointer_stroke_style")
                .remove("orig_pointer_scale")
                .remove("orig_close_direct_touch_class_name")
                .remove("orig_direct_service_field")
                .remove("orig_ocr_button")
                .remove("orig_ocr_handle")
                .remove(PREF_PATCH_SAVED)
                .commit();
        systemSettingsApplied = false;
        if (cmd.length() > 0) {
            try {
                runSuCapture(cmd.toString());
            } catch (Exception e) {
                Log.e(TAG, "restoreTouchpadSystemSettings failed", e);
            }
        }
    }

    private static void appendRestore(StringBuilder cmd, String ns, String key, String value) {
        if (value == null) return;
        if (cmd.length() > 0) cmd.append("; ");
        if (value.isEmpty() || "null".equals(value)) {
            cmd.append("settings delete ").append(ns).append(' ').append(key);
        } else {
            cmd.append("settings put ").append(ns).append(' ').append(key).append(" '")
                    .append(value.replace("'", "'\\''")).append('\'');
        }
    }

    private String runSuCapture(String cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = readStream(p.getInputStream());
        p.waitFor();
        return out;
    }

    private void runSuAsync(final String cmd) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    readStream(p.getInputStream());
                    p.waitFor();
                } catch (Exception e) {
                    Log.e(TAG, "su failed: " + cmd, e);
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private String bindToDisplay(int displayId) {
        String apk = getPackageCodePath();
        String cmd = "CLASSPATH=" + apk
                + " app_process /system/bin --nice-name=touchpad_bind dev.touchpad.BindHelper " + displayId;
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = readStream(p.getInputStream());
            p.waitFor();
            Log.i(TAG, "bind result: " + out);
            return out;
        } catch (Exception e) {
            Log.e(TAG, "bind failed", e);
            return "ERR " + e;
        }
    }

    // ---- PadView gestures -> display actions ----

    @Override
    public void onDesktopGesture() {
        int did = externalDisplayId >= 0 ? externalDisplayId : findExternalDisplayId();
        if (did >= 0) {
            runSuAsync("am start --display " + did + " --windowingMode 1 -n dev.touchpad/.DesktopActivity");
        }
    }

    @Override
    public void onBackGesture() {
        int did = externalDisplayId >= 0 ? externalDisplayId : findExternalDisplayId();
        if (did >= 0) {
            runSuAsync("input -d " + did + " keyevent KEYCODE_BACK");
        }
    }

    @Override
    public void onExitGesture() {
        finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (dm != null) {
            dm.registerDisplayListener(this, main);
        }
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (dm != null) {
            try {
                dm.unregisterDisplayListener(this);
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("auto", false)) autoStarted = true;
        if (dm != null) refresh();
    }

    @Override
    protected void onDestroy() {
        synchronized (lock) {
            connectGeneration++;
        }
        if (pad != null) pad.resetState();
        restoreNavMode();
        restoreTouchpadSystemSettings();
        pointer.stop();
        super.onDestroy();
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

    // ---- touchpad surface ----

    static class PadView extends View {
        private static final String LTAG = "TouchpadPad";
        private static final int ZONE_CENTER = 0;
        private static final int ZONE_LEFT = 1;
        private static final int ZONE_RIGHT = 2;
        private static final int ZONE_BOTTOM = 3;

        private final Pointer pointer;
        private final PadCallbacks cb;
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final float touchSlop;
        private final float scrollUnit;
        private final float density;
        private final Paint hintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final java.util.HashSet<Integer> ignoredIds = new java.util.HashSet<>();
        volatile float sensitivity = 1.3f;
        volatile boolean blackout = false;

        private boolean fingerDown;
        private int activeId = -1;
        private float downX, downY, lastX, lastY;
        private long downTime;
        private boolean moving;
        private boolean pendingDouble;
        private boolean dragging;
        private long lastTapTime;
        private boolean ignoreUntilUp;
        private boolean scrolling;
        private boolean scrollMoved;
        private boolean twoFingerTapCandidate;
        private long scrollStart;
        private float lastCenterX, lastCenterY;
        private float scrollAccX, scrollAccY;
        private float remX, remY;

        // single-finger edge zones (vertical scroll / horizontal scroll / Back / Desktop)
        private int downZone = ZONE_CENTER;
        private boolean zoneScrolling;
        private boolean zoneMoved;
        private float zoneStartX, zoneStartY, zoneLastX, zoneLastY;
        private float zoneAccX, zoneAccY;

        private int multiFingers;
        private boolean multiMoved;
        private boolean multiHandled;
        private long multiDownTime;
        private float multiStartX, multiStartY;

        private final Runnable dragHoldRunnable = new Runnable() {
            @Override
            public void run() {
                if (fingerDown && pendingDouble && !dragging) {
                    dragging = true;
                    pointer.button(Pointer.BTN_LEFT, true);
                }
            }
        };

        private final Runnable multiLongPress = new Runnable() {
            @Override
            public void run() {
                if (multiFingers >= 3 && !multiMoved && !multiHandled) {
                    multiHandled = true;
                    cb.onExitGesture();
                }
            }
        };

        PadView(Context ctx, Pointer sharedPointer, PadCallbacks callbacks) {
            super(ctx);
            pointer = sharedPointer;
            cb = callbacks;
            density = ctx.getResources().getDisplayMetrics().density;
            touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            scrollUnit = 26f * density;
            hintPaint.setColor(0x33FFFFFF);
            hintPaint.setTextAlign(Paint.Align.CENTER);
            hintPaint.setTextSize(14f * ctx.getResources().getDisplayMetrics().scaledDensity);
        }

        void resetState() {
            handler.removeCallbacks(dragHoldRunnable);
            handler.removeCallbacks(multiLongPress);
            if (dragging) pointer.button(Pointer.BTN_LEFT, false);
            ignoredIds.clear();
            activeId = -1;
            fingerDown = false;
            moving = false;
            pendingDouble = false;
            dragging = false;
            ignoreUntilUp = false;
            scrolling = false;
            scrollMoved = false;
            twoFingerTapCandidate = false;
            lastTapTime = 0;
            multiFingers = 0;
            multiMoved = false;
            multiHandled = false;
            downZone = ZONE_CENTER;
            zoneScrolling = false;
            zoneMoved = false;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (blackout) return;
            String[] lines = {
                    "触控板（手动模式提示）",
                    "中间：单指移动 · 轻触左键 · 双击按住拖动",
                    "左/右边缘：上下滑=上下滚动 · 向内横滑=返回",
                    "底边缘：左右滑=左右滚动（视频进度）· 上滑=桌面",
                    "双指：滚动 / 轻触右键",
                    "三指轻触=桌面 · 四指轻触=返回 · 三指长按=退出"
            };
            float lh = hintPaint.getTextSize() * 1.5f;
            float y = getHeight() / 2f - (lines.length - 1) * lh / 2f;
            for (String s : lines) {
                canvas.drawText(s, getWidth() / 2f, y, hintPaint);
                y += lh;
            }
        }

        /** Area close to the screen sides/top/bottom where a holding palm or finger may land by accident. */
        private boolean isGripPoint(float x, float y) {
            float side = Math.max(72f * density, getWidth() * 0.16f);
            float vedge = Math.max(56f * density, getHeight() * 0.06f);
            return x < side || x > getWidth() - side || y < vedge || y > getHeight() - vedge;
        }

        private int countEffective(MotionEvent e) {
            int c = 0;
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (!ignoredIds.contains(e.getPointerId(i))) c++;
            }
            return c;
        }

        private float effectiveAvgX(MotionEvent e) {
            float s = 0;
            int c = 0;
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (ignoredIds.contains(e.getPointerId(i))) continue;
                s += e.getX(i);
                c++;
            }
            return c > 0 ? s / c : 0f;
        }

        private float effectiveAvgY(MotionEvent e) {
            float s = 0;
            int c = 0;
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (ignoredIds.contains(e.getPointerId(i))) continue;
                s += e.getY(i);
                c++;
            }
            return c > 0 ? s / c : 0f;
        }

        private void sendMove(float dx, float dy) {
            remX += dx;
            remY += dy;
            int ix = (int) remX;
            int iy = (int) remY;
            if (ix == 0 && iy == 0) return;
            remX -= ix;
            remY -= iy;
            pointer.moveClamped(ix, iy);
        }

        private int zoneAt(float x, float y) {
            float edgeW = Math.max(64f * density, getWidth() * 0.11f);
            float bottomH = Math.max(72f * density, getHeight() * 0.08f);
            if (y >= getHeight() - bottomH) return ZONE_BOTTOM;
            if (x <= edgeW) return ZONE_LEFT;
            if (x >= getWidth() - edgeW) return ZONE_RIGHT;
            return ZONE_CENTER;
        }

        private void initSingle(int id, float x, float y, long now) {
            activeId = id;
            fingerDown = true;
            moving = false;
            dragging = false;
            ignoreUntilUp = false;
            scrolling = false;
            scrollMoved = false;
            twoFingerTapCandidate = false;
            multiFingers = 0;
            multiMoved = false;
            multiHandled = false;
            downX = lastX = x;
            downY = lastY = y;
            downTime = now;
            remX = remY = 0;
            downZone = zoneAt(x, y);
            zoneScrolling = false;
            zoneMoved = false;
            zoneStartX = zoneLastX = x;
            zoneStartY = zoneLastY = y;
            zoneAccX = zoneAccY = 0;
            handler.removeCallbacks(dragHoldRunnable);
            if (downZone == ZONE_CENTER
                    && now - lastTapTime <= ViewConfiguration.getDoubleTapTimeout()) {
                pendingDouble = true;
                handler.postDelayed(dragHoldRunnable, ViewConfiguration.getDoubleTapTimeout() + 30);
            } else {
                pendingDouble = false;
            }
        }

        private void finishSingle(long now) {
            if (!fingerDown) return;
            fingerDown = false;
            handler.removeCallbacks(dragHoldRunnable);
            if (downZone != ZONE_CENTER) {
                long dur = now - downTime;
                boolean isTap = !zoneScrolling && !zoneMoved && dur < 500;
                if (isTap && downZone == ZONE_BOTTOM) {
                    pointer.click(Pointer.BTN_LEFT);
                }
                downZone = ZONE_CENTER;
                zoneScrolling = false;
                zoneMoved = false;
                pendingDouble = false;
                lastTapTime = 0;
                return;
            }
            if (pendingDouble) {
                pendingDouble = false;
                if (dragging) {
                    pointer.button(Pointer.BTN_LEFT, false);
                    dragging = false;
                } else {
                    pointer.click(Pointer.BTN_LEFT);
                    lastTapTime = 0;
                }
            } else {
                if (!moving) {
                    pointer.click(Pointer.BTN_LEFT);
                    lastTapTime = now;
                }
                moving = false;
            }
        }

        private void startMulti(MotionEvent e, int eff, long now) {
            handler.removeCallbacks(dragHoldRunnable);
            if (dragging) {
                pointer.button(Pointer.BTN_LEFT, false);
                dragging = false;
            }
            pendingDouble = false;
            moving = false;
            zoneScrolling = false;
            zoneMoved = false;
            scrolling = false;
            activeId = -1;
            fingerDown = false;
            multiFingers = eff;
            multiMoved = false;
            multiHandled = false;
            multiDownTime = now;
            multiStartX = effectiveAvgX(e);
            multiStartY = effectiveAvgY(e);
            handler.removeCallbacks(multiLongPress);
            handler.postDelayed(multiLongPress, 1500);
        }

        private void finishMulti() {
            handler.removeCallbacks(multiLongPress);
            long dur = SystemClock.uptimeMillis() - multiDownTime;
            if (!multiMoved && !multiHandled && dur < 500) {
                if (multiFingers >= 4) {
                    cb.onBackGesture();
                } else {
                    cb.onDesktopGesture();
                }
            }
            multiFingers = 0;
            multiMoved = false;
            multiHandled = false;
            fingerDown = false;
            moving = false;
            pendingDouble = false;
            dragging = false;
            ignoreUntilUp = false;
            twoFingerTapCandidate = false;
            scrolling = false;
            activeId = -1;
            handler.removeCallbacks(dragHoldRunnable);
        }

        private void finishTwoFingerUp() {
            if (twoFingerTapCandidate) {
                pointer.click(Pointer.BTN_RIGHT);
            }
            ignoreUntilUp = false;
            twoFingerTapCandidate = false;
            fingerDown = false;
            moving = false;
            pendingDouble = false;
            dragging = false;
            scrolling = false;
            activeId = -1;
            handler.removeCallbacks(dragHoldRunnable);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    long now = SystemClock.uptimeMillis();
                    handler.removeCallbacks(dragHoldRunnable);
                    handler.removeCallbacks(multiLongPress);
                    if (dragging) {
                        pointer.button(Pointer.BTN_LEFT, false);
                        dragging = false;
                    }
                    ignoredIds.clear();
                    ignoreUntilUp = false;
                    scrolling = false;
                    scrollMoved = false;
                    twoFingerTapCandidate = false;
                    multiFingers = 0;
                    multiMoved = false;
                    multiHandled = false;
                    int id = e.getPointerId(0);
                    float x = e.getX(0);
                    float y = e.getY(0);
                    pointer.syncPosition();
                    initSingle(id, x, y, now);
                    android.util.Log.d(LTAG, "DOWN id=" + id + " x=" + (int) x + " y=" + (int) y
                            + " size=" + (int) e.getTouchMajor(0) + " zone=" + downZone
                            + " grip=" + isGripPoint(x, y));
                    return true;
                }
                case MotionEvent.ACTION_POINTER_DOWN: {
                    int aIdx = e.getActionIndex();
                    int newId = e.getPointerId(aIdx);
                    float nx = e.getX(aIdx);
                    float ny = e.getY(aIdx);
                    long now = SystemClock.uptimeMillis();
                    android.util.Log.d(LTAG, "PTR_DOWN id=" + newId + " eff=" + countEffective(e)
                            + " x=" + (int) nx + " y=" + (int) ny + " size=" + (int) e.getTouchMajor(aIdx)
                            + " active=" + activeId + " zone=" + downZone + " grip=" + isGripPoint(nx, ny));
                    if (activeId == -1 && !scrolling && multiFingers < 3) {
                        if (isGripPoint(nx, ny)) {
                            ignoredIds.add(newId);
                            return true;
                        }
                        ignoredIds.clear();
                        initSingle(newId, nx, ny, now);
                        return true;
                    }
                    if (isGripPoint(nx, ny)) {
                        ignoredIds.add(newId);
                        android.util.Log.d(LTAG, "ignore grip pointer id=" + newId);
                        return true;
                    }
                    if (multiFingers >= 3) {
                        int eff = countEffective(e);
                        if (eff > multiFingers) multiFingers = eff;
                        return true;
                    }
                    if (scrolling) {
                        int eff = countEffective(e);
                        if (eff >= 3) startMulti(e, eff, now);
                        return true;
                    }
                    // A stationary edge touch followed by a center finger: likely the palm touched first.
                    boolean activeStationary = !moving && !dragging && !pendingDouble
                            && !zoneScrolling && !zoneMoved;
                    boolean activeAtEdge = downZone != ZONE_CENTER || isGripPoint(downX, downY);
                    if (activeStationary && activeAtEdge) {
                        if (activeId >= 0) ignoredIds.add(activeId);
                        initSingle(newId, nx, ny, now);
                        android.util.Log.d(LTAG, "promote center pointer id=" + newId);
                        return true;
                    }
                    int eff = countEffective(e);
                    if (eff >= 3) {
                        startMulti(e, eff, now);
                    } else if (eff >= 2) {
                        handler.removeCallbacks(dragHoldRunnable);
                        if (dragging) {
                            pointer.button(Pointer.BTN_LEFT, false);
                            dragging = false;
                        }
                        pendingDouble = false;
                        moving = false;
                        zoneScrolling = false;
                        zoneMoved = false;
                        downZone = ZONE_CENTER;
                        activeId = -1;
                        fingerDown = false;
                        scrolling = true;
                        scrollMoved = false;
                        twoFingerTapCandidate = false;
                        scrollStart = now;
                        scrollAccX = scrollAccY = 0;
                        lastCenterX = effectiveAvgX(e);
                        lastCenterY = effectiveAvgY(e);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (multiFingers >= 3) {
                        if (!multiMoved) {
                            float dx = effectiveAvgX(e) - multiStartX;
                            float dy = effectiveAvgY(e) - multiStartY;
                            if (Math.hypot(dx, dy) > touchSlop * 2) {
                                multiMoved = true;
                                handler.removeCallbacks(multiLongPress);
                            }
                        }
                        return true;
                    }
                    if (ignoreUntilUp) return true;
                    if (scrolling) {
                        if (countEffective(e) >= 2) {
                            float cx = effectiveAvgX(e);
                            float cy = effectiveAvgY(e);
                            scrollAccX += cx - lastCenterX;
                            scrollAccY += cy - lastCenterY;
                            lastCenterX = cx;
                            lastCenterY = cy;
                            while (scrollAccY >= scrollUnit) {
                                pointer.scroll(1, 0);
                                scrollAccY -= scrollUnit;
                                scrollMoved = true;
                            }
                            while (scrollAccY <= -scrollUnit) {
                                pointer.scroll(-1, 0);
                                scrollAccY += scrollUnit;
                                scrollMoved = true;
                            }
                            while (scrollAccX >= scrollUnit) {
                                pointer.scroll(0, 1);
                                scrollAccX -= scrollUnit;
                                scrollMoved = true;
                            }
                            while (scrollAccX <= -scrollUnit) {
                                pointer.scroll(0, -1);
                                scrollAccX += scrollUnit;
                                scrollMoved = true;
                            }
                        }
                        return true;
                    }
                    int ai = activeId >= 0 ? e.findPointerIndex(activeId) : -1;
                    if (ai >= 0 && fingerDown) {
                        float x = e.getX(ai);
                        float y = e.getY(ai);
                        if (downZone != ZONE_CENTER) {
                            float tdx = x - zoneStartX;
                            float tdy = y - zoneStartY;
                            float threshold = touchSlop * 1.5f;
                            if (!zoneScrolling && !zoneMoved) {
                                if (downZone == ZONE_BOTTOM) {
                                    if (Math.abs(tdx) > threshold && Math.abs(tdx) > Math.abs(tdy)) {
                                        zoneScrolling = true;
                                    } else if (tdy < -threshold && Math.abs(tdy) > Math.abs(tdx)) {
                                        zoneMoved = true;
                                        cb.onDesktopGesture();
                                    } else if (Math.abs(tdy) > threshold) {
                                        zoneMoved = true;
                                    }
                                } else {
                                    if (Math.abs(tdy) > threshold && Math.abs(tdy) > Math.abs(tdx)) {
                                        zoneScrolling = true;
                                    } else if (Math.abs(tdx) > threshold && Math.abs(tdx) > Math.abs(tdy)) {
                                        boolean inward = (downZone == ZONE_LEFT) ? (tdx > 0) : (tdx < 0);
                                        zoneMoved = true;
                                        if (inward) cb.onBackGesture();
                                    }
                                }
                                zoneLastX = x;
                                zoneLastY = y;
                                zoneAccX = 0;
                                zoneAccY = 0;
                                return true;
                            }
                            if (zoneMoved) return true;
                            if (zoneScrolling) {
                                float dx = x - zoneLastX;
                                float dy = y - zoneLastY;
                                zoneLastX = x;
                                zoneLastY = y;
                                if (downZone == ZONE_BOTTOM) {
                                    zoneAccX += dx;
                                    while (zoneAccX >= scrollUnit) {
                                        pointer.scroll(0, 1);
                                        zoneAccX -= scrollUnit;
                                    }
                                    while (zoneAccX <= -scrollUnit) {
                                        pointer.scroll(0, -1);
                                        zoneAccX += scrollUnit;
                                    }
                                } else {
                                    zoneAccY += dy;
                                    while (zoneAccY >= scrollUnit) {
                                        pointer.scroll(1, 0);
                                        zoneAccY -= scrollUnit;
                                    }
                                    while (zoneAccY <= -scrollUnit) {
                                        pointer.scroll(-1, 0);
                                        zoneAccY += scrollUnit;
                                    }
                                }
                                return true;
                            }
                            return true;
                        }
                        if (pendingDouble) {
                            if (!dragging) {
                                if (Math.hypot(x - downX, y - downY) > touchSlop) {
                                    handler.removeCallbacks(dragHoldRunnable);
                                    dragging = true;
                                    pointer.button(Pointer.BTN_LEFT, true);
                                    remX = remY = 0;
                                    sendMove((x - downX) * sensitivity, (y - downY) * sensitivity);
                                    lastX = x;
                                    lastY = y;
                                }
                            } else {
                                sendMove((x - lastX) * sensitivity, (y - lastY) * sensitivity);
                                lastX = x;
                                lastY = y;
                            }
                            return true;
                        }
                        if (!moving) {
                            if (Math.hypot(x - downX, y - downY) > touchSlop) {
                                moving = true;
                                remX = remY = 0;
                                lastX = x;
                                lastY = y;
                            }
                            return true;
                        }
                        sendMove((x - lastX) * sensitivity, (y - lastY) * sensitivity);
                        lastX = x;
                        lastY = y;
                    }
                    return true;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int uIdx = e.getActionIndex();
                    int upId = e.getPointerId(uIdx);
                    long now = SystemClock.uptimeMillis();
                    boolean wasIgnored = ignoredIds.remove(upId);
                    int remaining = 0;
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        int id = e.getPointerId(i);
                        if (id != upId && !ignoredIds.contains(id)) remaining++;
                    }
                    android.util.Log.d(LTAG, "PTR_UP id=" + upId + " ignored=" + wasIgnored
                            + " remain=" + remaining + " multi=" + multiFingers + " scrolling=" + scrolling);
                    if (wasIgnored) return true;
                    if (multiFingers >= 3) {
                        if (remaining == 0) finishMulti();
                        return true;
                    }
                    if (ignoreUntilUp) {
                        if (remaining == 0) finishTwoFingerUp();
                        return true;
                    }
                    if (scrolling) {
                        boolean tapCandidate = !scrollMoved && (now - scrollStart) < 350;
                        if (remaining == 0) {
                            twoFingerTapCandidate = tapCandidate;
                            finishTwoFingerUp();
                        } else {
                            twoFingerTapCandidate = tapCandidate;
                            ignoreUntilUp = true;
                            scrolling = false;
                            fingerDown = false;
                            activeId = -1;
                            moving = false;
                            pendingDouble = false;
                            handler.removeCallbacks(dragHoldRunnable);
                        }
                        return true;
                    }
                    if (upId == activeId) {
                        finishSingle(now);
                        activeId = -1;
                        return true;
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    long now = SystemClock.uptimeMillis();
                    int count = e.getPointerCount();
                    int upId = e.getPointerId(0);
                    android.util.Log.d(LTAG, "UP id=" + upId + " count=" + count
                            + " multi=" + multiFingers + " active=" + activeId);
                    if (multiFingers >= 3) {
                        finishMulti();
                    } else if (ignoreUntilUp) {
                        finishTwoFingerUp();
                    } else if (activeId == upId && fingerDown) {
                        finishSingle(now);
                        activeId = -1;
                    }
                    ignoredIds.clear();
                    handler.removeCallbacks(multiLongPress);
                    scrolling = false;
                    multiFingers = 0;
                    multiMoved = false;
                    multiHandled = false;
                    downZone = ZONE_CENTER;
                    zoneScrolling = false;
                    zoneMoved = false;
                    ignoreUntilUp = false;
                    twoFingerTapCandidate = false;
                    fingerDown = false;
                    moving = false;
                    pendingDouble = false;
                    activeId = -1;
                    return true;
                }
                case MotionEvent.ACTION_CANCEL: {
                    android.util.Log.d(LTAG, "CANCEL pointers=" + e.getPointerCount()
                            + " active=" + activeId + " ignored=" + ignoredIds.size());
                    resetState();
                    return true;
                }
                default:
                    return super.onTouchEvent(e);
            }
        }
    }
}
