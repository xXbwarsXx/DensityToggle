package com.dt.toggle;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.util.HashSet;
import java.util.Set;

/** Config shared by the activity and the accessibility service. */
public class Prefs {

    private static final String FILE = "dt";
    private static final String K_WATCHED = "watched";
    private static final String K_DPI = "dpi";
    private static final String K_AUTO_SHRUNK = "auto_shrunk";
    private static final String K_SMALL = "small";
    private static final String K_STOCK = "stock";
    private static final String K_AUTO_PKG = "auto_pkg";
    private static final String K_APPLIED = "auto_applied";
    /** Per-app override, K_APP_DPI + package name -> int. */
    private static final String K_APP_DPI = "dpi.";
    private static final String K_KB_PAUSE = "kb_pause";
    private static final String K_KB_PAUSED = "kb_paused";
    /** Per-app full-size-typing override, K_APP_KB + package -> boolean. */
    private static final String K_APP_KB = "kb.";
    private static final String K_REACH = "reach";
    private static final String K_REACH_MODE = "reach_mode";
    private static final String K_REACH_ALPHA = "reach_alpha";
    /** Per-app Reach override, K_APP_REACH + package -> boolean (default on). */
    private static final String K_APP_REACH = "reach.";

    public static final int DEFAULT_AUTO_DPI = 140;

    public static SharedPreferences get(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------- watched set

    /** Packages that should trigger an automatic shrink. */
    public static Set<String> watched(Context c) {
        Set<String> out = new HashSet<String>();
        String raw = get(c).getString(K_WATCHED, "");
        if (raw != null && raw.length() > 0) {
            String[] parts = raw.split(",");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i].trim();
                if (p.length() > 0) {
                    out.add(p);
                }
            }
        }
        return out;
    }

    public static void setWatched(Context c, Set<String> pkgs) {
        StringBuilder sb = new StringBuilder();
        for (String p : pkgs) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(p);
        }
        get(c).edit().putString(K_WATCHED, sb.toString()).apply();
    }

    // ------------------------------------------------------------------ values

    /** Default density for watched apps without their own override. */
    public static int autoDpi(Context c) {
        return get(c).getInt(K_DPI, DEFAULT_AUTO_DPI);
    }

    public static void setAutoDpi(Context c, int dpi) {
        get(c).edit().putInt(K_DPI, clamp(dpi)).apply();
    }

    /** Density to use for one specific app: its override, else the default. */
    public static int dpiFor(Context c, String pkg) {
        return get(c).getInt(K_APP_DPI + pkg, autoDpi(c));
    }

    /** True when the app has its own value rather than following the default. */
    public static boolean hasDpiFor(Context c, String pkg) {
        return get(c).contains(K_APP_DPI + pkg);
    }

    public static void setDpiFor(Context c, String pkg, int dpi) {
        get(c).edit().putInt(K_APP_DPI + pkg, clamp(dpi)).apply();
    }

    public static void clearDpiFor(Context c, String pkg) {
        get(c).edit().remove(K_APP_DPI + pkg).apply();
    }

    /** Which package the current automatic shrink was applied for. */
    public static String autoPkg(Context c) {
        String s = get(c).getString(K_AUTO_PKG, "");
        return s == null ? "" : s;
    }

    public static void setAutoPkg(Context c, String pkg) {
        get(c).edit().putString(K_AUTO_PKG, pkg).apply();
    }

    /** The dpi the automatic shrink actually set, -1 when none. */
    public static int appliedDpi(Context c) {
        return get(c).getInt(K_APPLIED, -1);
    }

    public static void setAppliedDpi(Context c, int dpi) {
        get(c).edit().putInt(K_APPLIED, dpi).apply();
    }

    /**
     * Setting: lift the shrink while the keyboard is on screen. Off by
     * default - lifting mid-typing makes apps resize distractingly, and PIN
     * pads (Bitwarden) bounce between densities. Turn it on per app only when
     * a real text keyboard's gestures break at a very low density; even then
     * it only acts below KB_SAFE_DPI.
     */
    public static boolean kbPause(Context c) {
        return get(c).getBoolean(K_KB_PAUSE, false);
    }

    public static void setKbPause(Context c, boolean v) {
        get(c).edit().putBoolean(K_KB_PAUSE, v).apply();
    }

    /**
     * Per-app override of the full-size typing setting. Unset apps follow the
     * global default live; once toggled in the picker the app is pinned.
     * Bitwarden-style PIN screens want "stay shrunk": their keyboard is a
     * numeric pad that works fine tiny, and lifting for it makes the app
     * bounce between densities on every unlock.
     */
    public static boolean kbLiftFor(Context c, String pkg) {
        return get(c).getBoolean(K_APP_KB + pkg, kbPause(c));
    }

    public static boolean hasKbLiftFor(Context c, String pkg) {
        return get(c).contains(K_APP_KB + pkg);
    }

    public static void setKbLiftFor(Context c, String pkg, boolean v) {
        get(c).edit().putBoolean(K_APP_KB + pkg, v).apply();
    }

    /**
     * State: an auto shrink is logically active but temporarily lifted for
     * the keyboard. autoPkg/appliedDpi keep describing the shrink to restore.
     */
    public static boolean kbPaused(Context c) {
        return get(c).getBoolean(K_KB_PAUSED, false);
    }

    public static void setKbPaused(Context c, boolean v) {
        get(c).edit().putBoolean(K_KB_PAUSED, v).apply();
    }

    /** Density used by the manual SHRINK button. */
    public static int manualDpi(Context c, int stock) {
        return get(c).getInt(K_SMALL, Math.max(120, stock * 3 / 4 / 10 * 10));
    }

    public static void setManualDpi(Context c, int dpi) {
        get(c).edit().putInt(K_SMALL, clamp(dpi)).apply();
    }

    public static int stock(Context c, int fallback) {
        return get(c).getInt(K_STOCK, fallback);
    }

    public static void setStock(Context c, int dpi) {
        get(c).edit().putInt(K_STOCK, dpi).apply();
    }

    /** True when the shrink currently in effect was applied automatically. */
    public static boolean autoShrunk(Context c) {
        return get(c).getBoolean(K_AUTO_SHRUNK, false);
    }

    public static void setAutoShrunk(Context c, boolean v) {
        get(c).edit().putBoolean(K_AUTO_SHRUNK, v).apply();
    }

    public static int clamp(int dpi) {
        return Math.max(100, Math.min(640, dpi));
    }

    /**
     * Reach mode - the floating button that lists an app's clickable controls
     * hidden outside the round display and taps them by proxy. Corner
     * controls are physically unreachable on round hardware at ANY density
     * (this affects unshrunk apps too), and proxy-clicking is the only
     * workaround that exists (see CLAUDE.md).
     *
     *   OFF      never shown (default)
     *   WATCHED  shown while a watched app is in front
     *   ALL      shown for every app except home and this app
     */
    public static final int REACH_OFF = 0;
    public static final int REACH_WATCHED = 1;
    public static final int REACH_ALL = 2;

    public static int reachMode(Context c) {
        // Default ON for scaled apps: shrinking is what pushes controls into
        // the clipped corners, so a shrunk app gets the workaround out of the
        // box. The main-screen pill cycles off / shrunk apps / all apps.
        return get(c).getInt(K_REACH_MODE, REACH_WATCHED);
    }

    public static void setReachMode(Context c, int mode) {
        get(c).edit().putInt(K_REACH_MODE, mode).apply();
    }

    /** Reach chip opacity, percent (10-90). Default matches the design's
     *  translucent grey (~35%). */
    public static final int DEFAULT_REACH_ALPHA = 35;

    public static int reachAlpha(Context c) {
        return get(c).getInt(K_REACH_ALPHA, DEFAULT_REACH_ALPHA);
    }

    public static void setReachAlpha(Context c, int pct) {
        get(c).edit().putInt(K_REACH_ALPHA,
                Math.max(10, Math.min(90, pct))).apply();
    }

    /**
     * Per-app Reach override: whether the chip may show for this app when the
     * global mode would allow it. Default true - the picker chip turns it off
     * for apps where the button is noise.
     */
    public static boolean reachAllowedFor(Context c, String pkg) {
        return get(c).getBoolean(K_APP_REACH + pkg, true);
    }

    public static void setReachAllowedFor(Context c, String pkg, boolean v) {
        get(c).edit().putBoolean(K_APP_REACH + pkg, v).apply();
    }

    // ------------------------------------------------- accessibility self-enable

    /**
     * Packages whose windows are transient system surfaces (shade, keyboard),
     * not destinations. WatchService holds the shrink when one of these takes
     * focus while a watched app is still on screen - otherwise a notification
     * sliding in would revert density mid-video. Add to this if something on
     * your watch causes flicker.
     */
    public static boolean isIgnored(String pkg) {
        return pkg.contains("systemui")
                || pkg.endsWith(".sysui")
                || pkg.contains("inputmethod")
                // Samsung's keyboard doesn't have "inputmethod" in its package
                // name, and on some builds its PIN pad surfaces as a regular
                // application window - which read as "another app took over"
                // and triggered a restore mid-unlock.
                || pkg.contains("honeyboard")
                || isTransientSurface(pkg);
    }

    /**
     * Fullscreen system overlays that take the foreground briefly and then
     * return to the app beneath them - unlike the watch face, seeing one does
     * NOT mean the user left. The One UI media-output picker
     * (com.samsung.android.wearable.media.sessions) auto-appears when a video
     * starts playing; treating it as "another app" restored density mid-video
     * and left YouTube mis-scaled. Keep this list narrow: anything added here
     * holds the shrink while it is in front.
     */
    public static boolean isTransientSurface(String pkg) {
        return pkg.contains("wearable.media.session");
    }

    private static String component(Context c) {
        return new ComponentName(c, WatchService.class).flattenToString();
    }

    public static boolean serviceEnabled(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return on != null && on.contains(component(c));
    }

    /**
     * Turns the accessibility service on by writing the same secure setting the
     * Settings app writes. Unlike display density, AccessibilityManagerService
     * really does observe this one, so it takes effect immediately.
     *
     * Needs WRITE_SECURE_SETTINGS, which this app already holds.
     * Returns false if the write was refused - caller should fall back to
     * opening accessibility settings.
     */
    public static boolean setServiceEnabled(Context c, boolean enable) {
        try {
            String me = component(c);
            String cur = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur == null) {
                cur = "";
            }

            String next;
            if (enable) {
                if (cur.contains(me)) {
                    next = cur;
                } else {
                    next = cur.length() == 0 ? me : cur + ":" + me;
                }
            } else {
                StringBuilder sb = new StringBuilder();
                String[] parts = cur.split(":");
                for (int i = 0; i < parts.length; i++) {
                    String p = parts[i].trim();
                    if (p.length() > 0 && !p.equals(me)) {
                        if (sb.length() > 0) {
                            sb.append(':');
                        }
                        sb.append(p);
                    }
                }
                next = sb.toString();
            }

            Settings.Secure.putString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            Settings.Secure.putInt(c.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, next.length() == 0 ? 0 : 1);
            return serviceEnabled(c) == enable;
        } catch (Throwable t) {
            Density.lastError = "accessibility: " + t.getClass().getSimpleName();
            return false;
        }
    }
}
