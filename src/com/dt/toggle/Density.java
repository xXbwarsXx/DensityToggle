package com.dt.toggle;

import android.os.IBinder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Changes display density from inside an ordinary app.
 *
 * Why this can work at all:
 *
 *   WindowManagerService.setForcedDisplayDensityForUser() is guarded by
 *   WRITE_SECURE_SETTINGS. That is the ONLY gate. `adb shell wm density`
 *   succeeds because the shell uid holds that permission - not because of
 *   anything magic about being a shell.
 *
 *   So an app that has been granted WRITE_SECURE_SETTINGS (once, via
 *   `pm grant`, which persists forever) is allowed to make the same call.
 *
 * v1 of this app held the right permission and then used it to write a
 * settings row that nothing reads. The permission was never the problem;
 * the API was. This makes the binder call instead.
 *
 * Remaining obstacle: IWindowManager is hidden API, so we go through
 * reflection, and try progressively harder to get there. Every attempt
 * records why it failed so the watch UI can show it.
 */
public class Density {

    /** Which route worked, e.g. "binder/direct". Empty until something succeeds. */
    public static String lastMethod = "";

    /** Why the last attempt failed. Empty on success. */
    public static String lastError = "";

    private static boolean exemptionAttempted = false;

    // ---------------------------------------------------------------- public

    /** Force density to dpi. Returns true if any route worked. */
    public static boolean set(int dpi) {
        return run("setForcedDisplayDensityForUser", dpi);
    }

    /** Back to the panel's own density. */
    public static boolean reset() {
        return run("clearForcedDisplayDensityForUser", -1);
    }

    /** The panel's built-in density, or -1 if it can't be read. */
    public static int physicalDensity() {
        try {
            Object wm = windowManager();
            Method m = wm.getClass().getMethod("getInitialDisplayDensity", int.class);
            Object r = m.invoke(wm, 0);
            if (r instanceof Integer) {
                return (Integer) r;
            }
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            exempt();
            Object wm = windowManager();
            Method m = wm.getClass().getMethod("getInitialDisplayDensity", int.class);
            Object r = m.invoke(wm, 0);
            if (r instanceof Integer) {
                return (Integer) r;
            }
        } catch (Throwable ignored) {
            // fall through
        }
        return -1;
    }

    // --------------------------------------------------------------- routes

    private static boolean run(String method, int dpi) {
        // 1. Plain reflection. Works if targetSdk keeps us off the hidden-API
        //    blocklist (this app targets 27 deliberately).
        if (attempt(method, dpi, "direct")) {
            return true;
        }
        // 2. Same call after asking the runtime to exempt hidden APIs.
        exempt();
        if (attempt(method, dpi, "exempt")) {
            return true;
        }
        // 3. Shell out to `wm`. Only helps if /system/bin/wm still makes a
        //    direct binder call rather than routing through `cmd`, which is
        //    restricted to shell/root - so this may well fail. Cheap to try.
        return execWm(dpi);
    }

    private static boolean attempt(String method, int dpi, String tag) {
        try {
            Object wm = windowManager();
            if (dpi >= 0) {
                Method m = wm.getClass().getMethod(method, int.class, int.class, int.class);
                m.invoke(wm, 0, dpi, 0);          // displayId 0, density, user 0
            } else {
                Method m = wm.getClass().getMethod(method, int.class, int.class);
                m.invoke(wm, 0, 0);               // displayId 0, user 0
            }
            lastMethod = "binder/" + tag;
            lastError = "";
            return true;
        } catch (Throwable t) {
            lastError = tag + ": " + describe(t);
            return false;
        }
    }

    private static boolean execWm(int dpi) {
        try {
            String[] cmd = dpi >= 0
                    ? new String[]{"wm", "density", String.valueOf(dpi)}
                    : new String[]{"wm", "density", "reset"};
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            java.lang.Process p = pb.start();
            StringBuilder out = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                out.append(line).append(' ');
            }
            int rc = p.waitFor();
            String text = out.toString().trim();
            if (rc == 0 && text.isEmpty()) {
                lastMethod = "exec wm";
                lastError = "";
                return true;
            }
            lastError = "exec: rc=" + rc + (text.isEmpty() ? "" : " " + text);
            return false;
        } catch (Throwable t) {
            lastError = "exec: " + describe(t);
            return false;
        }
    }

    // ---------------------------------------------------------------- plumbing

    private static Object windowManager() throws Exception {
        Class<?> serviceManager = Class.forName("android.os.ServiceManager");
        Method getService = serviceManager.getMethod("getService", String.class);
        IBinder binder = (IBinder) getService.invoke(null, "window");
        if (binder == null) {
            throw new IllegalStateException("window service unavailable");
        }
        Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
        Method asInterface = stub.getMethod("asInterface", IBinder.class);
        return asInterface.invoke(null, binder);
    }

    /**
     * Ask ART to stop enforcing hidden-API restrictions for this process.
     * Done through double reflection because Method.invoke itself is filtered.
     * Best effort - silently does nothing on builds where it's been closed off.
     */
    private static void exempt() {
        if (exemptionAttempted) {
            return;
        }
        exemptionAttempted = true;
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);

            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(
                    vmRuntime, "getRuntime", new Class[0]);
            Method setExemptions = (Method) getDeclaredMethod.invoke(
                    vmRuntime, "setHiddenApiExemptions", new Class[]{String[].class});

            Object runtime = getRuntime.invoke(null);
            setExemptions.invoke(runtime, new Object[]{new String[]{"L"}});
        } catch (Throwable ignored) {
            // Nothing to do - the caller will report the real failure.
        }
    }

    /** Unwrap reflection wrappers so the watch shows the actual cause. */
    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause instanceof InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        String name = cause.getClass().getSimpleName();
        String msg = cause.getMessage();
        if (msg == null || msg.length() == 0) {
            return name;
        }
        if (msg.length() > 90) {
            msg = msg.substring(0, 90);
        }
        return name + ": " + msg;
    }
}
