package dev.touchpad;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Long-lived root helper used to read the real system cursor position on a given display.
 * Commands on stdin:
 *   pos <displayId>  -> prints "POS <x> <y>" or "NULL" (cursor not on that display) or "ERR ..."
 *   quit             -> exit
 */
public class CursorHelper {
    public static void main(String[] args) {
        try {
            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "input");
            Object im = Class.forName("android.hardware.input.IInputManager$Stub")
                    .getMethod("asInterface", Class.forName("android.os.IBinder"))
                    .invoke(null, binder);
            java.lang.reflect.Method getPos = im.getClass()
                    .getMethod("getCursorPositionInPhysicalDisplay", int.class);
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("pos")) {
                    String resp;
                    try {
                        int did = Integer.parseInt(line.substring(3).trim());
                        Object p = getPos.invoke(im, did);
                        if (p == null) {
                            resp = "NULL";
                        } else {
                            float x = ((Number) p.getClass().getField("x").get(p)).floatValue();
                            float y = ((Number) p.getClass().getField("y").get(p)).floatValue();
                            resp = "POS " + x + " " + y;
                        }
                    } catch (Throwable t) {
                        resp = "ERR " + unwrap(t);
                    }
                    System.out.println(resp);
                    System.out.flush();
                } else if (line.equals("quit")) {
                    break;
                }
            }
        } catch (Throwable t) {
            System.out.println("ERR " + unwrap(t));
            System.out.flush();
        }
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof java.lang.reflect.InvocationTargetException) {
            Throwable c = ((java.lang.reflect.InvocationTargetException) t).getTargetException();
            return c != null ? c : t;
        }
        return t;
    }
}
