package com.dt.toggle;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Watches which app is in front and applies / removes the shrink.
 *
 * Foreground detection is window-list based, not event based. The old
 * event-only version had a blind spot: leaving a watched app for the watch
 * face produced only sysui events, which were ignored as "transient", so the
 * shrink was never undone. Now events merely schedule an evaluation, and the
 * evaluation reads getWindows() to see what is actually on screen:
 *
 *   - active application window is a watched app  -> shrink to its dpi
 *   - a watched app still has a window up but a system surface (shade,
 *     dialog) took focus                          -> hold, it is transient
 *   - no watched app on screen at all             -> restore
 *
 * Every density change starts a short cooldown (COOLDOWN_MS) during which the
 * reconfiguration events it causes are ignored, so the service never chases
 * its own tail into a resize loop.
 *
 * On top of that, two launch shortcuts act BEFORE the debounced scan, so a
 * watched app never lays out at stock density and then gets rescaled
 * mid-launch (which visibly mangles apps that handle density themselves):
 *
 *   1. A click on the launcher whose label matches a watched app's name
 *      shrinks immediately - before the app process even starts.
 *   2. The first window event carrying a watched package (the system splash
 *      window has the app's package name) shrinks immediately instead of
 *      waiting out the debounce.
 *
 * Both are guesses, so a short grace period stops the scan from restoring
 * until the app's real window has had time to appear; if the guess was wrong
 * the scan restores right after the grace runs out.
 *
 * Needs canRetrieveWindowContent + flagRetrieveInteractiveWindows in the
 * service config, otherwise getWindows() returns an empty list and we fall
 * back to the old event heuristic.
 *
 * Implements Runnable directly instead of using an anonymous Runnable - R8
 * 8.2.2 crashes when dexing anonymous classes (CLAUDE.md invariant 2).
 */
public class WatchService extends AccessibilityService
        implements Runnable, View.OnClickListener {

    /**
     * Window events arrive in bursts, especially right after a density change
     * reconfigures the foreground app. Settling before acting avoids flicker.
     */
    private static final long DEBOUNCE_MS = 400;

    /**
     * After a launch-shortcut shrink, how long the scan must wait for the
     * app's window before it may conclude "nothing watched here" and restore.
     */
    private static final long LAUNCH_GRACE_MS = 2500;


    /**
     * After the service changes density, ignore the burst of window events the
     * reconfiguration produces for this long. Without it, lifting density for
     * the keyboard can itself dismiss the keyboard, which reads as "keyboard
     * gone" -> re-shrink -> field re-focuses -> keyboard reopens: an endless
     * resize loop. The cooldown lets each change settle before the next.
     */
    private static final long COOLDOWN_MS = 1200;

    /**
     * A single scan concluding "nothing watched on screen" can be a lie: while
     * windows churn (keyboard sliding in, activity switches, our own density
     * change) the watched app's window root is briefly unreadable. Restores
     * must be confirmed by a second scan this long after the first before they
     * are believed - otherwise apps got yanked to stock density mid-unlock.
     */
    private static final long RESTORE_CONFIRM_MS = 800;

    /**
     * Heartbeat rescan intervals. One UI Watch emits NO accessibility event
     * when a cached task is brought back to the foreground (warm resume), so
     * events alone miss those transitions entirely - see Heartbeat.java.
     */
    private static final long HEARTBEAT_ON_MS = 3000;
    private static final long HEARTBEAT_IDLE_MS = 30000;

    /** Logcat tag: read decisions live with `adb logcat -s DensityToggle`. */
    private static final String TAG = "DensityToggle";

    private final Handler handler = new Handler();
    private Heartbeat heartbeat;

    // ---- Reach: proxy-tap controls hidden outside the round display -------
    private View reachChip;
    private View reachPanel;
    private final ArrayList<AccessibilityNodeInfo> reachNodes =
            new ArrayList<AccessibilityNodeInfo>();

    /** Foreground package the chip was last shown for - a change closes the
     *  panel so stale entries never hover over a different app. */
    private String chipPkg;

    /** Opacity the chip was last built with; a settings change rebuilds it. */
    private int chipAlpha = -1;

    /** Uptime until which self-induced reconfiguration events are ignored. */
    private long suppressUntil;

    /** When a scan first concluded "restore"; 0 = no restore pending. */
    private long restoreCandidateAt;

    /** Last non-transient event package - fallback when getWindows() is unusable. */
    private String lastEventPkg;

    /** When lastEventPkg was seen (uptime). Stale events must not be trusted
     *  as "this app is in front" - see EVENT_FRESH_MS. */
    private long lastEventAt;

    /**
     * How long an event package counts as evidence of the foreground app.
     * Fresh = a watched app is launching (secure apps hide their window root,
     * so the event is all we have). Stale = could be anything - a warm resume
     * that fired no events once left lastEventPkg pointing at the PREVIOUS
     * app, and trusting it applied the previous app's density to the new one.
     */
    private static final long EVENT_FRESH_MS = 4000;

    /** Uptime until which restores are held back for an in-flight launch. */
    private long holdRestoreUntil;

    /** Lowercase launcher label -> package, for the watched apps only. */
    private HashMap<String, String> labelToPkg;

    /** The watched set labelToPkg was built from, to know when to rebuild. */
    private Set<String> labelsFor;

    /** What one window scan saw. Named class, not anonymous - see CLAUDE.md. */
    static class Snapshot {
        boolean authoritative;   // getWindows() returned a usable list
        String active;           // package owning the active application window
        boolean watchedVisible;  // a watched app still has a window on screen
        boolean imeVisible;      // an input method window is on screen
        boolean anyAppWindow;    // some application window exists, readable or not
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.eventTypes |= AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                        | AccessibilityEvent.TYPE_WINDOWS_CHANGED
                        | AccessibilityEvent.TYPE_VIEW_CLICKED;
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                setServiceInfo(info);
            }
        } catch (Throwable ignored) {
            // The XML config is the real source; this is belt and braces.
        }
        // Recover from a shrink left behind by a reboot or crash: evaluate
        // shortly after connecting without waiting for an event.
        handler.removeCallbacks(this);
        handler.postDelayed(this, 1500);
        // Start the warm-resume safety net (see Heartbeat.java).
        if (heartbeat == null) {
            heartbeat = new Heartbeat(this);
        }
        handler.removeCallbacks(heartbeat);
        handler.postDelayed(heartbeat, HEARTBEAT_ON_MS);
    }

    /** Called by Heartbeat: rescan if the screen is on, then re-arm. */
    void heartbeatTick() {
        boolean interactive = true;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                interactive = pm.isInteractive();
            }
        } catch (Throwable ignored) {
            // Assume interactive; a spare scan is harmless.
        }
        if (interactive) {
            run();
        }
        handler.postDelayed(heartbeat,
                interactive ? HEARTBEAT_ON_MS : HEARTBEAT_IDLE_MS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            handleClick(event);
            return;
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            return;
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            CharSequence raw = event.getPackageName();
            if (raw != null && raw.length() > 0) {
                String pkg = raw.toString();
                Log.d(TAG, "event WINDOW_STATE pkg=" + pkg
                        + " ignored=" + Prefs.isIgnored(pkg)
                        + " watched=" + Prefs.watched(this).contains(pkg));
                if (!Prefs.isIgnored(pkg)) {
                    lastEventPkg = pkg;
                    lastEventAt = SystemClock.uptimeMillis();
                    // Launch shortcut 2: the splash window already carries the
                    // app's package. Shrink now - after the debounce the app
                    // has laid out at stock density and rescales badly.
                    if (!pkg.equals(getPackageName())
                            && Prefs.watched(this).contains(pkg)) {
                        shortcutApply(pkg);
                    }
                }
            }
        }
        handler.removeCallbacks(this);
        handler.postDelayed(this, DEBOUNCE_MS);
    }

    /**
     * Launch shortcut 1: a tap on something whose label is a watched app's
     * name, outside that app itself, is almost certainly its launcher icon.
     * Shrinking here beats the app's process start, so it cold-starts at the
     * right density. A wrong guess is undone by the scan after the grace.
     */
    private void handleClick(AccessibilityEvent event) {
        CharSequence raw = event.getPackageName();
        String src = raw == null ? "" : raw.toString();
        if (src.equals(getPackageName())) {
            return; // our own app picker lists exactly these labels
        }
        Set<String> watched = Prefs.watched(this);
        if (watched.isEmpty() || watched.contains(src)) {
            return; // clicks inside a watched app are just usage, not a launch
        }
        ensureLabels(watched);
        String pkg = matchLabel(event);
        if (pkg != null) {
            shortcutApply(pkg);
        }
    }

    /**
     * Event-shortcut shrink: act now, let the window scan reconcile later.
     *
     * The launch grace (and the cancel of any pending restore) is only armed
     * when this actually changes density. A watched app's window TEARDOWN
     * fires the same WINDOW_STATE event as its launch; arming the grace on
     * that no-op "apply" as you LEAVE the app kept deferring the restore -
     * once per stray event, indefinitely under a live media session - which
     * was the "doesn't resize back after YouTube" bug.
     */
    private void shortcutApply(String pkg) {
        if (applyFor(pkg)) {
            holdRestoreUntil = SystemClock.uptimeMillis() + LAUNCH_GRACE_MS;
            restoreCandidateAt = 0; // a pending restore is now definitely wrong
        }
    }

    private void ensureLabels(Set<String> watched) {
        if (labelToPkg != null && watched.equals(labelsFor)) {
            return;
        }
        HashMap<String, String> map = new HashMap<String, String>();
        PackageManager pm = getPackageManager();
        for (String pkg : watched) {
            try {
                CharSequence label = pm.getApplicationInfo(pkg, 0).loadLabel(pm);
                if (label != null) {
                    map.put(label.toString().trim().toLowerCase(), pkg);
                }
            } catch (Throwable ignored) {
                // uninstalled since being picked - skip
            }
        }
        labelToPkg = map;
        labelsFor = new HashSet<String>(watched);
    }

    /** The watched package whose label the clicked thing carries, or null. */
    private String matchLabel(AccessibilityEvent event) {
        String hit = lookupLabel(event.getContentDescription());
        if (hit != null) {
            return hit;
        }
        List<CharSequence> texts = event.getText();
        if (texts != null) {
            for (int i = 0; i < texts.size(); i++) {
                hit = lookupLabel(texts.get(i));
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    private String lookupLabel(CharSequence cs) {
        if (cs == null || labelToPkg == null) {
            return null;
        }
        String s = cs.toString().trim().toLowerCase();
        return s.length() == 0 ? null : labelToPkg.get(s);
    }

    /** Debounced: decide what density the current screen contents deserve. */
    @Override
    public void run() {
        long now = SystemClock.uptimeMillis();
        if (now < suppressUntil) {
            // A density change we just made is still settling - don't react to
            // its own reconfiguration events. Re-check once it has settled.
            handler.removeCallbacks(this);
            handler.postDelayed(this, suppressUntil - now + 30);
            return;
        }

        Set<String> watched = Prefs.watched(this);
        Snapshot s = scan(watched);
        String own = getPackageName();

        // Primary truth: UsageStats. The window scan is unreliable here -
        // roots are unreadable for surface-heavy apps (YouTube, chronically)
        // and warm resumes fire no events at all - but the system's own
        // activity ledger always knows the foreground package. Needs the
        // GET_USAGE_STATS appop (one adb line, done by the installer);
        // without it usageForeground() returns UNKNOWN and the legacy
        // event+scan heuristics below decide instead.
        String usageFg = usageForeground();
        if (usageFg != null) {
            Log.d(TAG, "usage fg=" + ("".equals(usageFg) ? "(home)" : usageFg)
                    + " ime=" + s.imeVisible
                    + " shrunk=" + Prefs.autoShrunk(this));
            if (usageFg.equals(own)) {
                restoreCandidateAt = 0;
                setChipFor(usageFg, false);
                return; // our own screen is the manual control surface
            }
            if (watched.contains(usageFg)) {
                holdRestoreUntil = 0;
                restoreCandidateAt = 0;
                applyFor(usageFg);
                setChipFor(usageFg,
                        Prefs.reachMode(this) != Prefs.REACH_OFF
                                && Prefs.reachAllowedFor(this, usageFg));
                return;
            }
            if (!"".equals(usageFg) && Prefs.isTransientSurface(usageFg)
                    && Prefs.autoShrunk(this)) {
                restoreCandidateAt = 0;
                return; // media-output picker etc. - the app returns after
            }
            // Home, or a non-watched app. In ALL mode the chip serves every
            // real THIRD-PARTY app - corners are clipped at stock density
            // too. System apps (Settings, sysui surfaces) are excluded: they
            // are designed for the round screen and never need reaching.
            boolean otherApp = !"".equals(usageFg) && !Prefs.isIgnored(usageFg)
                    && !isSystemApp(usageFg);
            setChipFor(usageFg,
                    otherApp && Prefs.reachMode(this) == Prefs.REACH_ALL
                            && Prefs.reachAllowedFor(this, usageFg));
            maybeRestore();
            return;
        }

        // Secure apps (Bitwarden and every password manager set FLAG_SECURE)
        // hide their window content from accessibility, so the scan reads
        // active=null even while they are genuinely in front. Their EVENT
        // package name is not restricted, so when the scan sees an app window
        // it cannot identify, trust the last event package instead. The watch
        // face is NOT secure - it reads as sysui, not null - so this does not
        // reintroduce the watch-face-return blind spot.
        String eff = s.active;
        boolean fromEvent = false;
        boolean staleWatchedEvent = false;
        if (eff == null && s.anyAppWindow && lastEventPkg != null
                && !lastEventPkg.equals(own) && watched.contains(lastEventPkg)) {
            if (now - lastEventAt <= EVENT_FRESH_MS) {
                eff = lastEventPkg;
                fromEvent = true;
            } else {
                // Unreadable app window and only a stale watched event to go
                // on: do NOT infer the foreground from it (a silent warm
                // resume once got the PREVIOUS app's density applied), and do
                // not restore either (an idle secure app looks exactly like
                // this). Hold; the heartbeat resolves it within seconds.
                staleWatchedEvent = true;
            }
        }

        Log.d(TAG, "scan auth=" + s.authoritative + " active=" + s.active
                + " eff=" + eff + (fromEvent ? "(event)" : "")
                + " watchedVis=" + s.watchedVisible + " ime=" + s.imeVisible
                + " anyApp=" + s.anyAppWindow + " lastEvt=" + lastEventPkg
                + " watchedCount=" + watched.size()
                + " shrunk=" + Prefs.autoShrunk(this));

        if (s.authoritative) {
            if (own.equals(s.active)) {
                restoreCandidateAt = 0;
                setChipFor(own, false);
                Log.d(TAG, "-> own app, no action");
                return; // our own screen is the manual control surface
            }
            if (eff != null && watched.contains(eff)) {
                holdRestoreUntil = 0; // launch confirmed, grace no longer needed
                restoreCandidateAt = 0;
                Log.d(TAG, "-> watched active: apply " + eff);
                applyFor(eff);
                setChipFor(eff, Prefs.reachMode(this) != Prefs.REACH_OFF
                        && Prefs.reachAllowedFor(this, eff));
                // fromEvent means the active window was unreadable (a secure
                // app) and we INFERRED the watched app from the last event.
                // That inference can be a stale blind glimpse taken the instant
                // you leave the app - on the idle watch face nothing else fires
                // to correct it, so the shrink would be stranded. Re-check
                // shortly: a settled scan reads the real foreground (the watch
                // face as sysui) and restores. Self-terminates once a scan can
                // read the active window again, so it is not a constant poll.
                if (fromEvent) {
                    Log.d(TAG, "-> (inferred from event) re-check scheduled");
                    handler.removeCallbacks(this);
                    handler.postDelayed(this, 1500);
                }
                return;
            }
            if (s.watchedVisible
                    && (s.active == null || Prefs.isIgnored(s.active))) {
                restoreCandidateAt = 0;
                Log.d(TAG, "-> transient surface over watched app: hold");
                return; // transient system surface above a watched app - hold
            }
            if (staleWatchedEvent && Prefs.autoShrunk(this)) {
                restoreCandidateAt = 0;
                Log.d(TAG, "-> unreadable app window, stale watched event ("
                        + lastEventPkg + "): hold");
                return;
            }
            if (s.active != null && Prefs.isTransientSurface(s.active)
                    && Prefs.autoShrunk(this)) {
                // A fullscreen transient overlay (media-output picker) is in
                // front and even hid the watched app's window from the list.
                // The user did not leave - the app returns when it dismisses.
                // NOTE: this must never match the watch face / sysui, or
                // returning home would strand the shrink (see invariant 6/7).
                restoreCandidateAt = 0;
                Log.d(TAG, "-> transient overlay active (" + s.active + "): hold");
                return;
            }
            Log.d(TAG, "-> nothing watched on screen: maybeRestore");
            boolean legacyOther = s.active != null && !own.equals(s.active)
                    && !Prefs.isIgnored(s.active) && !isSystemApp(s.active);
            setChipFor(s.active,
                    legacyOther && Prefs.reachMode(this) == Prefs.REACH_ALL
                            && Prefs.reachAllowedFor(this, s.active));
            maybeRestore();
            return;
        }

        // getWindows() unusable - degrade to the old event heuristic.
        String pkg = lastEventPkg;
        if (pkg == null || pkg.equals(own)) {
            return;
        }
        if (watched.contains(pkg)) {
            holdRestoreUntil = 0;
            applyFor(pkg);
        } else {
            maybeRestore();
        }
    }

    /**
     * Restore, but only carefully:
     *
     *  - not while a launch shortcut's grace is running (the app's window may
     *    not be up yet, and restoring now would hand it stock density for its
     *    first layout - the exact thing the shortcut exists to prevent);
     *  - never on a single scan's word - a restore must be re-confirmed
     *    RESTORE_CONFIRM_MS later, because window churn can briefly hide a
     *    watched app that is in fact still on screen.
     */
    private void maybeRestore() {
        long now = SystemClock.uptimeMillis();
        if (now < holdRestoreUntil) {
            handler.removeCallbacks(this);
            handler.postDelayed(this, 700);
            return;
        }
        if (!Prefs.autoShrunk(this)) {
            restoreCandidateAt = 0;
            return; // nothing of ours to undo
        }
        if (restoreCandidateAt == 0) {
            // First conclusion - note it and come back for the second look.
            restoreCandidateAt = now;
            handler.removeCallbacks(this);
            handler.postDelayed(this, RESTORE_CONFIRM_MS + 50);
            return;
        }
        if (now - restoreCandidateAt < RESTORE_CONFIRM_MS) {
            handler.removeCallbacks(this);
            handler.postDelayed(this,
                    RESTORE_CONFIRM_MS - (now - restoreCandidateAt) + 50);
            return;
        }
        restoreCandidateAt = 0;
        restoreIfAuto();
    }

    /**
     * The foreground package according to UsageStats, the system's own
     * activity ledger:
     *
     *   "com.x.y"  a package's activity is resumed and not yet paused
     *   ""         everything paused - the watch face / home is showing
     *              (the watch face is a wallpaper service, so it never fires
     *              a RESUMED event of its own; "last app paused" IS home)
     *   null       no usable data (appop not granted, or empty window) -
     *              caller must fall back to the event+scan heuristics
     */
    private String usageForeground() {
        try {
            android.app.usage.UsageStatsManager usm =
                    (android.app.usage.UsageStatsManager)
                            getSystemService("usagestats");
            if (usm == null) {
                return null;
            }
            long now = System.currentTimeMillis();
            android.app.usage.UsageEvents ev =
                    usm.queryEvents(now - 3600_000L, now);
            if (ev == null) {
                return null;
            }
            android.app.usage.UsageEvents.Event e =
                    new android.app.usage.UsageEvents.Event();
            String fg = null;
            boolean sawAny = false;
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                int t = e.getEventType();
                if (t == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    fg = e.getPackageName();
                    sawAny = true;
                } else if (t == android.app.usage.UsageEvents.Event.MOVE_TO_BACKGROUND) {
                    sawAny = true;
                    if (fg != null && fg.equals(e.getPackageName())) {
                        fg = null; // it left and nothing resumed since: home
                    }
                }
            }
            if (!sawAny) {
                return null; // no data - likely the appop is missing
            }
            return fg == null ? "" : fg;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Walk the interactive windows. A non-empty list means the retrieval flag
     * is honoured, so its contents can be trusted; an empty list means the
     * capability is missing and the caller must fall back.
     */
    private Snapshot scan(Set<String> watched) {
        Snapshot s = new Snapshot();
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws == null || ws.isEmpty()) {
                return s;
            }
            s.authoritative = true;
            for (int i = 0; i < ws.size(); i++) {
                AccessibilityWindowInfo w = ws.get(i);
                if (w == null) {
                    continue;
                }
                if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    s.imeVisible = true;
                    continue;
                }
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                    continue;
                }
                s.anyAppWindow = true;
                String pkg = windowPackage(w);
                if (pkg == null) {
                    continue;
                }
                if (watched.contains(pkg)) {
                    s.watchedVisible = true;
                }
                if (s.active == null && (w.isActive() || w.isFocused())) {
                    s.active = pkg;
                }
            }
        } catch (Throwable ignored) {
            // Treat as unusable; run() falls back to the event heuristic.
            s.authoritative = false;
        }
        return s;
    }

    /** The package owning a window, read from its root node. */
    private static String windowPackage(AccessibilityWindowInfo w) {
        AccessibilityNodeInfo root = null;
        try {
            root = w.getRoot();
            if (root == null) {
                return null;
            }
            CharSequence pkg = root.getPackageName();
            return pkg == null ? null : pkg.toString();
        } catch (Throwable t) {
            return null;
        } finally {
            if (root != null) {
                try {
                    root.recycle();
                } catch (Throwable ignored) {
                    // recycle() is a no-op on newer builds
                }
            }
        }
    }



    /** Start the cooldown that ignores the reconfiguration our change causes. */
    private void markChanged() {
        suppressUntil = SystemClock.uptimeMillis() + COOLDOWN_MS;
    }


    /**
     * Shrink to pkg's own density, re-applying when it differs from what's set.
     * Returns true only when a density change was actually made - callers use
     * this to tell a real (re)launch apart from a stray teardown event.
     */
    private boolean applyFor(String pkg) {
        int want = Prefs.dpiFor(this, pkg);
        if (Prefs.autoShrunk(this)
                && pkg.equals(Prefs.autoPkg(this))
                && want == Prefs.appliedDpi(this)) {
            return false; // exactly this shrink is already in effect
        }
        if (Density.set(want)) {
            Prefs.setAutoShrunk(this, true);
            Prefs.setAutoPkg(this, pkg);
            Prefs.setAppliedDpi(this, want);
            markChanged();
            Log.d(TAG, "SET density " + want + " for " + pkg);
            return true;
        }
        return false;
    }

    /** Only undo shrinks this service applied itself (CLAUDE.md invariant 5). */
    private void restoreIfAuto() {
        if (!Prefs.autoShrunk(this)) {
            return;
        }
        if (Density.reset()) {
            Prefs.setAutoShrunk(this, false);
            Prefs.setAutoPkg(this, "");
            Prefs.setAppliedDpi(this, -1);
            markChanged();
            Log.d(TAG, "RESTORE density to stock");
        }
    }

    // ------------------------------------------------------------------ reach

    /**
     * Show or hide the Reach chip for the given foreground package.
     * Accessibility services may add TYPE_ACCESSIBILITY_OVERLAY windows
     * without any extra permission. All sizes are physical pixels - the
     * service's dp scales with the shrink, which would make the chip tiny
     * exactly when it is needed.
     */
    private void setChipFor(String pkg, boolean show) {
        if (pkg != null && !pkg.equals(chipPkg)) {
            closePanel(); // app changed - never show stale entries over it
        }
        chipPkg = pkg;
        if (!show) {
            removeReachUi();
            return;
        }
        int wantAlpha = Prefs.reachAlpha(this);
        if (reachChip != null && wantAlpha == chipAlpha) {
            return; // already up at the right opacity
        }
        removeReachUi(); // rebuild (first show, or transparency changed)
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            int d = screenMin() / 10;
            TextView chip = new TextView(this);
            chip.setText("⌕");
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, d * 0.6f);
            // Translucent grey; opacity is user-set (Prefs.reachAlpha). The
            // glyph rides ~40% above the background so it stays legible at
            // low settings without glowing at high ones.
            int a = Math.round(wantAlpha * 2.55f);
            chip.setTextColor((Math.min(255, a + 100) << 24) | 0xFFFFFF);
            chip.setGravity(Gravity.CENTER);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor((a << 24) | 0x707078);
            chip.setBackground(bg);
            chipAlpha = wantAlpha;
            chip.setTag("chip");
            chip.setOnClickListener(this);
            WindowManager.LayoutParams lp = overlayParams(d, d);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = 4;
            wm.addView(chip, lp);
            reachChip = chip;
        } catch (Throwable t) {
            Log.d(TAG, "reach chip failed: " + t.getClass().getSimpleName());
        }
    }

    private WindowManager.LayoutParams overlayParams(int w, int h) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                w, h,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        return lp;
    }

    /** Chip and panel taps land here - the service is its own listener. */
    @Override
    public void onClick(View v) {
        Object raw = v.getTag();
        if (!(raw instanceof String)) {
            return;
        }
        String tag = (String) raw;
        if ("chip".equals(tag)) {
            if (reachPanel != null) {
                closePanel();
            } else {
                openPanel();
            }
        } else if ("reachx".equals(tag)) {
            closePanel();
        } else if ("keyboard".equals(tag)) {
            // Dismiss the input-method window directly. Do NOT send GLOBAL_ACTION_BACK:
            // on some Wear OS keyboards that action is also delivered to the app
            // after the IME closes, navigating away from the current screen.
            boolean dismissed = dismissKeyboard();
            if (dismissed) {
                closePanel();
            } else {
                // Keep the panel available while diagnosing unsupported IME actions.
                android.widget.Toast.makeText(this,
                        "Gboard diagnostic saved to DensityToggle log",
                        android.widget.Toast.LENGTH_LONG).show();
            }
        } else if (tag.startsWith("reach:")) {
            try {
                int i = Integer.parseInt(tag.substring(6));
                if (i >= 0 && i < reachNodes.size()) {
                    reachNodes.get(i).performAction(
                            AccessibilityNodeInfo.ACTION_CLICK);
                }
            } catch (Throwable ignored) {
                // node went stale between listing and tap - just close
            }
            closePanel();
        }
    }

    /**
     * Try only IME-owned accessibility actions. Never send BACK here: on
     * Wear OS that can escape the keyboard and reach the foreground app.
     * Dump Gboard's actual accessibility tree for device-specific diagnosis.
     */
    private boolean dismissKeyboard() {
        boolean foundIme = false;
        boolean accepted = false;
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            Log.i(TAG, "GBOARD_DIAG windows=" + (windows == null ? -1 : windows.size()));
            if (windows == null) return false;
            for (int i = 0; i < windows.size(); i++) {
                AccessibilityWindowInfo window = windows.get(i);
                if (window == null) continue;
                Log.i(TAG, "GBOARD_DIAG window[" + i + "] type=" + window.getType()
                        + " title=" + window.getTitle()
                        + " active=" + window.isActive()
                        + " focused=" + window.isFocused()
                        + " info=" + window);
                if (window.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                foundIme = true;
                AccessibilityNodeInfo root = null;
                try {
                    root = window.getRoot();
                } catch (Throwable t) {
                    Log.w(TAG, "GBOARD_DIAG getRoot failed", t);
                }
                if (root == null) {
                    Log.w(TAG, "GBOARD_DIAG IME root is null");
                    continue;
                }
                ArrayDeque<AccessibilityNodeInfo> queue =
                        new ArrayDeque<AccessibilityNodeInfo>();
                queue.add(root);
                int count = 0;
                while (!queue.isEmpty() && count < 250) {
                    AccessibilityNodeInfo node = queue.poll();
                    if (node == null) continue;
                    count++;
                    CharSequence text = node.getText();
                    CharSequence desc = node.getContentDescription();
                    CharSequence hint = node.getHintText();
                    List<AccessibilityNodeInfo.AccessibilityAction> actions =
                            node.getActionList();
                    StringBuilder actionText = new StringBuilder();
                    for (int x = 0; x < actions.size(); x++) {
                        if (actionText.length() > 0) actionText.append(',');
                        actionText.append(actions.get(x).getId())
                                .append(':').append(actions.get(x).getLabel());
                    }
                    Log.i(TAG, "GBOARD_DIAG node#" + count
                            + " class=" + node.getClassName()
                            + " text=" + text + " desc=" + desc + " hint=" + hint
                            + " id=" + node.getViewIdResourceName()
                            + " clickable=" + node.isClickable()
                            + " enabled=" + node.isEnabled()
                            + " actions=[" + actionText + "]");
                    for (int x = 0; x < actions.size(); x++) {
                        if (actions.get(x).getId()
                                == AccessibilityNodeInfo.ACTION_DISMISS) {
                            boolean ok = node.performAction(
                                    AccessibilityNodeInfo.ACTION_DISMISS);
                            Log.i(TAG, "GBOARD_DIAG ACTION_DISMISS node#" + count
                                    + " accepted=" + ok);
                            accepted |= ok;
                        }
                    }
                    for (int c = 0; c < node.getChildCount(); c++) {
                        AccessibilityNodeInfo child = node.getChild(c);
                        if (child != null) queue.add(child);
                    }
                }
                Log.i(TAG, "GBOARD_DIAG nodeCount=" + count);
            }
        } catch (Throwable t) {
            Log.e(TAG, "GBOARD_DIAG inspection failed", t);
        }
        Log.i(TAG, "GBOARD_DIAG result imeFound=" + foundIme
                + " actionAccepted=" + accepted);
        return accepted;
    }

    /** List the current app's clickable controls hidden outside the circle. */
    private void openPanel() {
        closePanel();
        collectClipped();
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            int sw = screenMin();

            LinearLayout list = new LinearLayout(this);
            list.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xF21D1B20);
            bg.setCornerRadius(sw / 12f);
            list.setBackground(bg);
            int pad = sw / 24;
            list.setPadding(pad, pad, pad, pad);

            // This action is always present, even when there are no clipped
            // controls. GLOBAL_ACTION_BACK dismisses the active IME on Wear OS
            // without requiring a keyboard-specific API or permission.
            list.addView(panelItem("⌨  Hide keyboard", "keyboard", sw, 0xFFEADDFF));

            if (reachNodes.isEmpty()) {
                list.addView(panelItem("No hidden controls found", "reachx", sw, 0xFF9A9AA6));
            } else {
                ArrayList<String> seen = new ArrayList<String>();
                for (int i = 0; i < reachNodes.size(); i++) {
                    String label = labelFor(reachNodes.get(i));
                    int dup = 0;
                    for (int j = 0; j < seen.size(); j++) {
                        if (seen.get(j).equals(label)) {
                            dup++;
                        }
                    }
                    seen.add(label);
                    if (dup > 0) {
                        label = label + " " + (dup + 1);
                    }
                    list.addView(panelItem(label, "reach:" + i, sw, 0xFFEADDFF));
                }
            }
            list.addView(panelItem("✕  close", "reachx", sw, 0xFF9A9AA6));

            ScrollView scroll = new ScrollView(this);
            scroll.addView(list);
            WindowManager.LayoutParams lp = overlayParams(
                    (int) (sw * 0.78f), WindowManager.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            wm.addView(scroll, lp);
            reachPanel = scroll;
        } catch (Throwable t) {
            Log.d(TAG, "reach panel failed: " + t.getClass().getSimpleName());
        }
    }

    private TextView panelItem(String text, String tag, int sw, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, sw / 16f);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        int p = sw / 30;
        t.setPadding(p, p, p, p);
        t.setClickable(true);
        t.setTag(tag);
        t.setOnClickListener(this);
        return t;
    }

    private void closePanel() {
        if (reachPanel != null) {
            try {
                ((WindowManager) getSystemService(WINDOW_SERVICE))
                        .removeView(reachPanel);
            } catch (Throwable ignored) {
                // already gone
            }
            reachPanel = null;
        }
        reachNodes.clear();
    }

    private void removeReachUi() {
        closePanel();
        if (reachChip != null) {
            try {
                ((WindowManager) getSystemService(WINDOW_SERVICE))
                        .removeView(reachChip);
            } catch (Throwable ignored) {
                // already gone
            }
            reachChip = null;
        }
    }

    /** Clickable nodes whose centre lies outside the inscribed circle. */
    private void collectClipped() {
        reachNodes.clear();
        int sw = screenMin();
        float cx = sw / 2f, cy = sw / 2f, r = sw / 2f - 6f;
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws == null) {
                return;
            }
            Rect b = new Rect();
            for (int i = 0; i < ws.size() && reachNodes.size() < 8; i++) {
                AccessibilityWindowInfo w = ws.get(i);
                if (w == null
                        || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                    continue;
                }
                AccessibilityNodeInfo root = null;
                try {
                    root = w.getRoot();
                } catch (Throwable ignored) {
                    // unreadable window
                }
                if (root == null) {
                    continue;
                }
                ArrayDeque<AccessibilityNodeInfo> q =
                        new ArrayDeque<AccessibilityNodeInfo>();
                q.add(root);
                while (!q.isEmpty() && reachNodes.size() < 8) {
                    AccessibilityNodeInfo n = q.poll();
                    if (n == null) {
                        continue;
                    }
                    for (int c = 0; c < n.getChildCount(); c++) {
                        AccessibilityNodeInfo k = n.getChild(c);
                        if (k != null) {
                            q.add(k);
                        }
                    }
                    if (n.isClickable() && n.isEnabled()) {
                        n.getBoundsInScreen(b);
                        float mx = b.exactCenterX(), my = b.exactCenterY();
                        double dist = Math.sqrt(
                                (mx - cx) * (mx - cx) + (my - cy) * (my - cy));
                        if (dist > r && b.intersects(0, 0, sw, sw)) {
                            reachNodes.add(n);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // best effort - panel shows what was found
        }
    }

    private String labelFor(AccessibilityNodeInfo n) {
        CharSequence cd = n.getContentDescription();
        if (cd != null && cd.length() > 0) {
            return cd.toString();
        }
        CharSequence tx = n.getText();
        if (tx != null && tx.length() > 0) {
            return tx.toString();
        }
        String id = n.getViewIdResourceName();
        if (id != null && id.contains("/")) {
            return id.substring(id.indexOf('/') + 1).replace('_', ' ');
        }
        // The app gave the control no name at all - describe where it is,
        // which is what the user actually needs to pick the right one.
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        int sw = screenMin();
        String v = b.centerY() < sw / 3 ? "top"
                : b.centerY() > 2 * sw / 3 ? "bottom" : "middle";
        String h = b.centerX() < sw / 3 ? "left"
                : b.centerX() > 2 * sw / 3 ? "right" : "center";
        return v + "-" + h + " control";
    }

    /** True for preinstalled/system packages; unknown packages count as
     *  system so the chip errs on the side of staying hidden. */
    private boolean isSystemApp(String pkg) {
        try {
            return (getPackageManager().getApplicationInfo(pkg, 0).flags
                    & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    private int screenMin() {
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            Point p = new Point();
            wm.getDefaultDisplay().getRealSize(p);
            return Math.min(p.x, p.y);
        } catch (Throwable t) {
            return 480;
        }
    }

    /** Don't strand the watch at 140 dpi if the service is turned off. */
    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacks(this);
        if (heartbeat != null) {
            handler.removeCallbacks(heartbeat);
        }
        removeReachUi();
        restoreIfAuto();
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }
}
