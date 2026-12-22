package dev.touchpad;

import android.os.IBinder;
import android.view.InputDevice;

/**
 * Runs as root via app_process. Binds the "Touchpad" virtual mouse device to an external
 * display so the pointer and its motion land on that display instead of the phone screen.
 * Usage: BindHelper <displayId>
 */
public class BindHelper {
    public static void main(String[] args) {
        try {
            int displayId = Integer.parseInt(args[0]);
            IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "input");
            Object im = Class.forName("android.hardware.input.IInputManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, b);

            int[] ids = (int[]) im.getClass().getMethod("getInputDeviceIds").invoke(im);
            String desc = null;
            for (int id : ids) {
                InputDevice d = (InputDevice) im.getClass().getMethod("getInputDevice", int.class).invoke(im, id);
                System.out.println("dev " + d.getId() + " name=" + d.getName());
                if ("Touchpad".equals(d.getName())) desc = d.getDescriptor();
            }
            if (desc == null) {
                System.out.println("ERR no Touchpad device");
                return;
            }

            Object g = Class.forName("android.hardware.display.DisplayManagerGlobal")
                    .getMethod("getInstance").invoke(null);
            Object info = g.getClass().getMethod("getDisplayInfo", int.class).invoke(g, displayId);
            String unique = (String) info.getClass().getField("uniqueId").get(info);
            if (unique == null || unique.isEmpty()) {
                System.out.println("ERR no uniqueId for display " + displayId);
                return;
            }
            im.getClass().getMethod("addUniqueIdAssociationByDescriptor", String.class, String.class)
                    .invoke(im, desc, unique);
            System.out.println("BOUND " + desc + " -> " + unique);
        } catch (Throwable t) {
            Throwable c = t;
            if (t instanceof java.lang.reflect.InvocationTargetException) {
                c = ((java.lang.reflect.InvocationTargetException) t).getTargetException();
            }
            System.out.println("ERR " + c);
            c.printStackTrace(System.out);
        }
    }
}
