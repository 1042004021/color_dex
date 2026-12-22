package dev.touchpad.xposed;

import android.view.Display;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Makes the WM Shell treat the phone's own (internal) display as NOT eligible for desktop
 * windowing, while leaving external displays eligible. Requires the desktop-mode boot prop
 * persist.wm.debug.desktop_mode_enforce_device_restrictions=false so external displays still
 * enter desktop mode.
 */
public class Hook implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpp) throws Throwable {
        if (!"com.android.systemui".equals(lpp.packageName)) return;
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.wm.shell.shared.desktopmode.DesktopStateImpl", lpp.classLoader);
            XposedBridge.hookAllMethods(cls, "isDesktopModeSupportedOnDisplay", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length != 1) return;
                        Object a = param.args[0];
                        if (a instanceof Display) {
                            if (((Display) a).getDisplayId() == Display.DEFAULT_DISPLAY) {
                                param.setResult(Boolean.FALSE);
                            }
                        } else if (a instanceof Integer) {
                            if (((Integer) a).intValue() == Display.DEFAULT_DISPLAY) {
                                param.setResult(Boolean.FALSE);
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("TouchpadXposed: " + t);
                    }
                }
            });
            XposedBridge.log("TouchpadXposed: hooked DesktopStateImpl.isDesktopModeSupportedOnDisplay");
        } catch (Throwable t) {
            XposedBridge.log("TouchpadXposed: desktop hook failed: " + t);
        }

        // ColorOS Launcher crashes with a NullPointerException in TaskKey(TaskInfo) when the
        // recents list contains an empty GroupedTaskInfo (both task infos null), which happens
        // while desktop mode is active on an external display. Drop those empty groups here so
        // the launcher (and the phone UI) never crashes.
        try {
            Class<?> rtc = XposedHelpers.findClass(
                    "com.android.wm.shell.recents.RecentTasksController", lpp.classLoader);
            XposedBridge.hookAllMethods(rtc, "getRecentTasks", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object res = param.getResult();
                        if (!(res instanceof java.util.ArrayList)) return;
                        java.util.ArrayList list = (java.util.ArrayList) res;
                        java.util.Iterator it = list.iterator();
                        while (it.hasNext()) {
                            Object g = it.next();
                            if (g == null) {
                                it.remove();
                                continue;
                            }
                            Object t1 = XposedHelpers.callMethod(g, "getTaskInfo1");
                            Object t2 = XposedHelpers.callMethod(g, "getTaskInfo2");
                            if (t1 == null && t2 == null) {
                                it.remove();
                                XposedBridge.log("TouchpadXposed: dropped empty GroupedTaskInfo");
                            }
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("TouchpadXposed: filter recent tasks failed: " + t);
                    }
                }
            });
            XposedBridge.log("TouchpadXposed: hooked RecentTasksController.getRecentTasks");
        } catch (Throwable t) {
            XposedBridge.log("TouchpadXposed: recent tasks hook failed: " + t);
        }
    }
}
