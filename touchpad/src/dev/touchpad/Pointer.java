package dev.touchpad;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Drives the virtual mouse device created through Android's uinput tool and keeps the real
 * pointer confined to the external display.
 *
 * The uinput JSON protocol only carries relative movement. Android applies its own cursor
 * transform (display scaling / acceleration) and moves the pointer to the phone display as soon
 * as it reaches the bottom edge of the top-positioned external display. That pointer display
 * change cancels the touch stream of TouchpadActivity (断触). To avoid this we:
 *  - read the real cursor position from InputManagerService through a small root helper,
 *  - calibrate the real-pixels-per-injected-unit scale for both axes,
 *  - clamp movement to a safe margin inside the external display,
 *  - periodically resync against the real cursor position and pull the cursor back if it drifts.
 */
public class Pointer {
    public static final int BTN_LEFT = 272;
    public static final int BTN_RIGHT = 273;
    public static final int BTN_MIDDLE = 274;

    private static final String TAG = "Touchpad";
    private static final int EDGE_MARGIN = 16;

    private static final String REGISTER =
            "{\"id\":1,\"command\":\"register\",\"name\":\"Touchpad\",\"vid\":6353,\"pid\":20107,\"bus\":\"usb\","
                    + "\"configuration\":[{\"type\":100,\"data\":[1,2]},{\"type\":101,\"data\":[272,273,274]},"
                    + "{\"type\":102,\"data\":[0,1,6,8]}]}";

    private Process proc;
    private PrintWriter out;

    private Process posProc;
    private PrintWriter posOut;
    private BufferedReader posIn;
    private final LinkedBlockingQueue<String> posQueue = new LinkedBlockingQueue<>();
    private boolean posBroken;

    private int boundDisplayId = -1;
    private int boundW, boundH;
    private float curX = -1f, curY = -1f;
    private float scaleX = 1f, scaleY = 1f;
    private float accInjX, accInjY;
    private boolean ready;
    private String layout = "right";
    private long lastSync;

    public synchronized boolean start(String apkPath) {
        stopInternal();
        try {
            ProcessBuilder pb = new ProcessBuilder("su", "-c", "uinput -");
            pb.redirectErrorStream(true);
            proc = pb.start();
            out = new PrintWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8), true);
            write(REGISTER);
            final Process p = proc;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[512];
                        while (p.getInputStream().read(buf) >= 0) {
                            // drain
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            startPosHelper(apkPath);
            return true;
        } catch (Exception e) {
            proc = null;
            out = null;
            return false;
        }
    }

    private void startPosHelper(String apkPath) {
        posBroken = false;
        posQueue.clear();
        try {
            String cmd = "CLASSPATH=" + apkPath
                    + " app_process /system/bin --nice-name=touchpad_cursor dev.touchpad.CursorHelper";
            ProcessBuilder pb = new ProcessBuilder("su", "-c", cmd);
            pb.redirectErrorStream(false);
            posProc = pb.start();
            posOut = new PrintWriter(new OutputStreamWriter(posProc.getOutputStream(), StandardCharsets.UTF_8), true);
            posIn = new BufferedReader(new InputStreamReader(posProc.getInputStream(), StandardCharsets.UTF_8));
            final Process p = posProc;
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String l;
                        while ((l = posIn.readLine()) != null) {
                            posQueue.offer(l);
                        }
                    } catch (Exception ignored) {
                    }
                    posQueue.offer("EOF");
                }
            });
            reader.setDaemon(true);
            reader.start();
            final InputStream err = p.getErrorStream();
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        byte[] buf = new byte[256];
                        while (err.read(buf) >= 0) {
                            // drain stderr so the helper cannot block
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            drain.setDaemon(true);
            drain.start();
        } catch (Exception e) {
            Log.w(TAG, "cursor helper start failed: " + e);
            posBroken = true;
            posProc = null;
            posOut = null;
            posIn = null;
        }
    }

    public synchronized boolean isRunning() {
        return proc != null && proc.isAlive() && out != null;
    }

    private void stopPosHelper() {
        try {
            if (posOut != null) posOut.close();
        } catch (Exception ignored) {
        }
        try {
            if (posProc != null) posProc.destroy();
        } catch (Exception ignored) {
        }
        posOut = null;
        posIn = null;
        posProc = null;
        posBroken = true;
        posQueue.clear();
    }

    private void stopInternal() {
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {
        }
        try {
            if (proc != null) proc.destroy();
        } catch (Exception ignored) {
        }
        out = null;
        proc = null;
        stopPosHelper();
        boundDisplayId = -1;
        boundW = 0;
        boundH = 0;
        curX = -1f;
        curY = -1f;
        scaleX = 1f;
        scaleY = 1f;
        accInjX = accInjY = 0f;
        ready = false;
        lastSync = 0;
    }

    public synchronized void stop() {
        stopInternal();
    }

    // ---- raw uinput helpers ----

    private void write(String line) {
        PrintWriter o = out;
        if (o == null) return;
        try {
            o.println(line);
            o.flush();
        } catch (Exception e) {
            // keep helper state; caller can detect !isRunning
            Log.w(TAG, "uinput write failed: " + e);
        }
    }

    public synchronized void move(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        write("{\"id\":1,\"command\":\"inject\",\"events\":[2,0," + dx + ",2,1," + dy + ",0,0,0]}");
    }

    public synchronized void button(int code, boolean down) {
        write("{\"id\":1,\"command\":\"inject\",\"events\":[1," + code + "," + (down ? 1 : 0) + ",0,0,0]}");
    }

    public synchronized void click(int code) {
        button(code, true);
        button(code, false);
    }

    public synchronized void scroll(int vertical, int horizontal) {
        if (vertical == 0 && horizontal == 0) return;
        StringBuilder sb = new StringBuilder("{\"id\":1,\"command\":\"inject\",\"events\":[");
        if (horizontal != 0) sb.append("2,6,").append(horizontal).append(',');
        if (vertical != 0) sb.append("2,8,").append(vertical).append(',');
        sb.append("0,0,0]}");
        write(sb.toString());
    }

    // ---- cursor position feedback ----

    private String queryResp(int displayId, long timeoutMs) {
        PrintWriter o = posOut;
        Process p = posProc;
        if (o == null || p == null || !p.isAlive() || posBroken) return "BROKEN";
        try {
            posQueue.clear();
            o.println("pos " + displayId);
            o.flush();
            String resp = posQueue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (resp == null) {
                Log.w(TAG, "cursor query timeout display=" + displayId);
                // Avoid desync from a late response: drop the helper and continue with tracking only.
                stopPosHelper();
                return "TIMEOUT";
            }
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "cursor query failed: " + e);
            stopPosHelper();
            return "ERROR";
        }
    }

    private static float[] parsePos(String resp) {
        if (resp == null || !resp.startsWith("POS ")) return null;
        try {
            String[] parts = resp.substring(4).trim().split("\\s+");
            if (parts.length < 2) return null;
            return new float[]{Float.parseFloat(parts[0]), Float.parseFloat(parts[1])};
        } catch (Exception e) {
            return null;
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private int[][] directionOrder(String pos) {
        if ("top".equals(pos)) {
            return new int[][]{{0, -4000}, {0, 4000}, {-4000, 0}, {4000, 0}};
        } else if ("bottom".equals(pos)) {
            return new int[][]{{0, 4000}, {0, -4000}, {-4000, 0}, {4000, 0}};
        } else if ("left".equals(pos)) {
            return new int[][]{{-4000, 0}, {4000, 0}, {0, -4000}, {0, 4000}};
        }
        return new int[][]{{4000, 0}, {-4000, 0}, {0, -4000}, {0, 4000}};
    }

    /** Closed loop move of the real cursor toward (cx, cy) on the given display. */
    private float[] centerOn(int displayId, float cx, float cy) {
        float[] cur = null;
        for (int i = 0; i < 24; i++) {
            String r = queryResp(displayId, 150);
            float[] p = parsePos(r);
            if (p == null) {
                Log.w(TAG, "centerOn query: " + r);
                return null;
            }
            cur = p;
            float ex = cx - cur[0];
            float ey = cy - cur[1];
            if (Math.abs(ex) <= 8f && Math.abs(ey) <= 8f) return cur;
            int mx = Math.round(ex * 0.6f);
            int my = Math.round(ey * 0.6f);
            mx = Math.max(-240, Math.min(240, mx));
            my = Math.max(-240, Math.min(240, my));
            if (mx == 0 && Math.abs(ex) > 4f) mx = ex > 0 ? 4 : -4;
            if (my == 0 && Math.abs(ey) > 4f) my = ey > 0 ? 4 : -4;
            move(mx, my);
            sleepQuiet(18);
        }
        return cur;
    }

    /** Measures real pixels moved per injected unit on both axes near the center. */
    private float[] measureScale(int displayId, float[] p0) {
        final int steps = 8;
        final int step = 10;
        for (int i = 0; i < steps; i++) {
            move(step, 0);
            sleepQuiet(10);
        }
        sleepQuiet(30);
        float[] p1 = parsePos(queryResp(displayId, 200));
        if (p1 == null) return null;
        float dx = p1[0] - p0[0];
        for (int i = 0; i < steps; i++) {
            move(0, step);
            sleepQuiet(10);
        }
        sleepQuiet(30);
        float[] p2 = parsePos(queryResp(displayId, 200));
        if (p2 == null) return null;
        float dy = p2[1] - p1[1];
        float sx = dx / (float) (steps * step);
        float sy = dy / (float) (steps * step);
        if (!(sx > 0.15f && sx < 6f)) sx = 1f;
        if (!(sy > 0.15f && sy < 6f)) sy = 1f;
        return new float[]{sx, sy};
    }

    /**
     * Calibrates and centers the pointer on the external display. Returns true when the pointer
     * is ready for confined relative movement.
     */
    public synchronized boolean calibrate(int displayId, int w, int h, String pos) {
        ready = false;
        boundDisplayId = displayId;
        boundW = w;
        boundH = h;
        layout = pos != null ? pos : "right";
        scaleX = scaleY = 1f;
        accInjX = accInjY = 0f;
        curX = curY = -1f;
        if (!isRunning()) {
            Log.w(TAG, "calibrate: uinput not running");
            return false;
        }
        // Check whether the helper is usable at all.
        String r = queryResp(displayId, 300);
        boolean helperOk = r.startsWith("POS") || "NULL".equals(r);
        if (!helperOk) {
            Log.w(TAG, "calibrate: cursor helper unavailable: " + r);
            return false;
        }
        float[] p = parsePos(r);
        if (p == null) {
            // Cursor is on another display. Try moving toward the external display.
            int[][] dirs = directionOrder(layout);
            for (int[] d : dirs) {
                move(d[0], d[1]);
                sleepQuiet(45);
                String rr = queryResp(displayId, 300);
                float[] pp = parsePos(rr);
                if (pp != null) {
                    p = pp;
                    break;
                }
                if (!rr.startsWith("POS") && !"NULL".equals(rr)) {
                    Log.w(TAG, "calibrate direction query failed: " + rr);
                    return false;
                }
            }
        }
        if (p == null) {
            Log.w(TAG, "calibrate: could not bring cursor to display " + displayId + " layout=" + layout);
            return false;
        }
        Log.i(TAG, "calibrate start display=" + displayId + " layout=" + layout + " size=" + w + "x" + h
                + " pos=" + p[0] + "," + p[1]);
        float cx = w / 2f;
        float cy = h / 2f;
        p = centerOn(displayId, cx, cy);
        if (p == null) {
            Log.w(TAG, "calibrate: center failed");
            return false;
        }
        float[] sc = measureScale(displayId, p);
        if (sc != null) {
            scaleX = sc[0];
            scaleY = sc[1];
            Log.i(TAG, "calibrate scale=" + scaleX + "," + scaleY);
        }
        // Recenter after the scale test.
        p = centerOn(displayId, cx, cy);
        if (p == null) {
            Log.w(TAG, "calibrate: final center failed");
            return false;
        }
        curX = clamp(p[0], EDGE_MARGIN, w - 1 - EDGE_MARGIN);
        curY = clamp(p[1], EDGE_MARGIN, h - 1 - EDGE_MARGIN);
        accInjX = accInjY = 0f;
        lastSync = SystemClock.uptimeMillis();
        ready = true;
        Log.i(TAG, "calibrated display=" + displayId + " size=" + w + "x" + h
                + " startPos=" + p[0] + "," + p[1] + " scale=" + scaleX + "," + scaleY);
        return true;
    }

    /** Fallback used only if the cursor feedback helper is unavailable. */
    public synchronized void setCursorBounds(int displayId, int w, int h, int x, int y) {
        boundDisplayId = displayId;
        boundW = w;
        boundH = h;
        scaleX = scaleY = 1f;
        accInjX = accInjY = 0f;
        curX = clamp(x, 0, w - 1);
        curY = clamp(y, 0, h - 1);
        ready = true;
        lastSync = SystemClock.uptimeMillis();
    }

    private boolean syncPositionLocked() {
        if (!ready || boundW <= 0 || boundH <= 0 || posBroken || posOut == null) return false;
        String r = queryResp(boundDisplayId, 40);
        if (!r.startsWith("POS")) {
            if ("NULL".equals(r)) {
                Log.w(TAG, "pointer left display " + boundDisplayId + ", recovering");
                recoverToDisplayLocked();
            }
            return false;
        }
        float[] p = parsePos(r);
        if (p == null) return false;
        float loX = EDGE_MARGIN;
        float hiX = boundW - 1 - EDGE_MARGIN;
        float loY = EDGE_MARGIN;
        float hiY = boundH - 1 - EDGE_MARGIN;
        float tx = clamp(p[0], loX, hiX);
        float ty = clamp(p[1], loY, hiY);
        if (Math.abs(tx - p[0]) > 1.5f || Math.abs(ty - p[1]) > 1.5f) {
            accInjX += (tx - p[0]) / Math.max(0.05f, scaleX);
            accInjY += (ty - p[1]) / Math.max(0.05f, scaleY);
            int ix = Math.round(accInjX);
            int iy = Math.round(accInjY);
            accInjX -= ix;
            accInjY -= iy;
            if (ix != 0 || iy != 0) move(ix, iy);
        }
        curX = tx;
        curY = ty;
        lastSync = SystemClock.uptimeMillis();
        return true;
    }

    private void recoverToDisplayLocked() {
        int[][] dirs = directionOrder(layout);
        for (int[] d : dirs) {
            move(d[0], d[1]);
            sleepQuiet(45);
            String r = queryResp(boundDisplayId, 150);
            float[] p = parsePos(r);
            if (p != null) {
                float[] c = centerOn(boundDisplayId, boundW / 2f, boundH / 2f);
                if (c != null) {
                    curX = clamp(c[0], EDGE_MARGIN, boundW - 1 - EDGE_MARGIN);
                    curY = clamp(c[1], EDGE_MARGIN, boundH - 1 - EDGE_MARGIN);
                    Log.i(TAG, "recovered pointer to display " + boundDisplayId
                            + " pos=" + curX + "," + curY);
                    return;
                }
            }
        }
        Log.w(TAG, "recover pointer failed");
    }

    /** Resyncs tracked position with the real cursor before starting a gesture. */
    public synchronized void syncPosition() {
        if (!ready) return;
        syncPositionLocked();
    }

    /** Moves the tracked pointer in real pixels, clamped to the external display. */
    public synchronized void moveClamped(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        if (!ready || boundW <= 0 || boundH <= 0 || curX < 0) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastSync > 120) {
            syncPositionLocked();
        }
        float loX = EDGE_MARGIN;
        float hiX = boundW - 1 - EDGE_MARGIN;
        float loY = EDGE_MARGIN;
        float hiY = boundH - 1 - EDGE_MARGIN;
        float tx = clamp(curX + dx, loX, hiX);
        float ty = clamp(curY + dy, loY, hiY);
        float rdx = tx - curX;
        float rdy = ty - curY;
        curX = tx;
        curY = ty;
        accInjX += rdx / Math.max(0.05f, scaleX);
        accInjY += rdy / Math.max(0.05f, scaleY);
        int ix = Math.round(accInjX);
        int iy = Math.round(accInjY);
        accInjX -= ix;
        accInjY -= iy;
        if (ix != 0 || iy != 0) move(ix, iy);
    }
}
