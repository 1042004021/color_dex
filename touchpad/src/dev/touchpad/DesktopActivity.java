package dev.touchpad;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Simple launcher drawn on the external display: app grid that launches apps on that display.
 */
public class DesktopActivity extends Activity {
    private GridLayout grid;
    private TextView header;

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);

        FrameLayout root = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF10141C, 0xFF171E2A, 0xFF0F1720});
        root.setBackground(bg);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(36), dp(24), dp(36), dp(24));

        header = new TextView(this);
        header.setTextColor(0xE6FFFFFF);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        header.setPadding(dp(4), dp(8), dp(4), dp(24));
        column.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        grid = new GridLayout(this);
        grid.setAlignmentMode(GridLayout.ALIGN_BOUNDS);
        grid.setUseDefaultMargins(false);
        scroll.addView(grid, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(column, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        }

        updateHeader(0);
        grid.post(new Runnable() {
            @Override
            public void run() {
                loadApps();
            }
        });

        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    new android.window.OnBackInvokedCallback() {
                        @Override
                        public void onBackInvoked() {
                            // The desktop page never closes on Back.
                        }
                    });
        }
    }

    private void updateHeader(int count) {
        int displayId = 0;
        Display d = getDisplay();
        if (d != null) displayId = d.getDisplayId();
        String s = "桌面 · 显示器 #" + displayId;
        if (count > 0) s += " · " + count + " 个应用";
        header.setText(s);
    }

    private void loadApps() {
        PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN, null);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> raw = pm.queryIntentActivities(main, 0);
        final List<ResolveInfo> apps = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        final List<String> seen = new ArrayList<>();
        for (ResolveInfo ri : raw) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if ("dev.touchpad".equals(pkg)) continue;
            // keep one launcher entry per package (merge work profiles etc. by component key)
            String key = pkg + "/" + ri.activityInfo.name;
            if (seen.contains(key)) continue;
            seen.add(key);
            String label;
            try {
                label = String.valueOf(ri.loadLabel(pm));
            } catch (Exception e) {
                label = pkg;
            }
            apps.add(ri);
            labels.add(label);
        }
        final List<Integer> order = new ArrayList<>();
        for (int i = 0; i < apps.size(); i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return labels.get(a).compareToIgnoreCase(labels.get(b));
            }
        });

        int width = grid.getWidth();
        if (width <= 0) width = 1800;
        int cellW = dp(168);
        int cols = Math.max(3, width / Math.max(1, cellW));
        grid.setColumnCount(cols);

        for (int idx : order) {
            final ResolveInfo ri = apps.get(idx);
            String label = labels.get(idx);
            final ComponentName cn = new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name);

            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(dp(8), dp(14), dp(8), dp(14));
            cell.setClickable(true);
            cell.setFocusable(true);

            ImageView iv = new ImageView(this);
            Drawable icon;
            try {
                icon = ri.loadIcon(pm);
            } catch (Exception e) {
                icon = null;
            }
            if (icon != null) iv.setImageDrawable(icon);
            int iconSize = dp(64);
            cell.addView(iv, new LinearLayout.LayoutParams(iconSize, iconSize));

            TextView tv = new TextView(this);
            tv.setText(label);
            tv.setTextColor(0xF0FFFFFF);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tv.setGravity(Gravity.CENTER_HORIZONTAL);
            tv.setMaxLines(1);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = dp(10);
            cell.addView(tv, tlp);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0x14FFFFFF);
            bg.setCornerRadius(dp(16));
            cell.setBackground(bg);

            cell.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    launchApp(cn);
                }
            });

            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = dp(168);
            lp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
            lp.setMargins(dp(6), dp(6), dp(6), dp(6));
            grid.addView(cell, lp);
        }
        updateHeader(apps.size());
    }

    private void launchApp(final ComponentName cn) {
        Display d = getDisplay();
        final int displayId = d != null ? d.getDisplayId() : 0;
        final String comp = cn.flattenToString();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ProcessBuilder pb = new ProcessBuilder("su", "-c",
                            "am start --display " + displayId + " --windowingMode 1 -n " + comp);
                    pb.redirectErrorStream(true);
                    Process p = pb.start();
                    java.io.InputStream in = p.getInputStream();
                    byte[] buf = new byte[512];
                    StringBuilder sb = new StringBuilder();
                    int n;
                    while ((n = in.read(buf)) >= 0) sb.append(new String(buf, 0, n));
                    p.waitFor();
                    android.util.Log.i("TouchpadDesktop", "launch " + comp + " -> " + sb);
                } catch (Exception e) {
                    android.util.Log.e("TouchpadDesktop", "su launch failed", e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Intent launch = new Intent(Intent.ACTION_MAIN);
                                launch.addCategory(Intent.CATEGORY_LAUNCHER);
                                ComponentName c = ComponentName.unflattenFromString(comp);
                                if (c != null) launch.setComponent(c);
                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                                startActivity(launch);
                            } catch (Exception ex) {
                                Toast.makeText(DesktopActivity.this, "打开失败: " + ex, Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void onBackPressed() {
        // The launcher itself stays open; use apps' own back button or the desktop icon on the touchpad.
    }
}
