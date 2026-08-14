package com.dt.toggle;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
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
 *   - ...but the keyboard is up, full-size typing is on, AND the app is
 *     shrunk below KB_SAFE_DPI                     -> lift the shrink while typing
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
public class WatchService extends AccessibilityService implements Runnable {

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
     * A keyboard over an app shrunk at or above this density is left alone.
     * Lifting only helps at very low dpi, where the watch keyboard switches to
     * a phone/tablet layout whose gestures break; above it, lifting just makes
     * the app resize distractingly the instant a field is focused. Apps that
     * auto-focus a field on launch (Bitwarden's unlock) were the worst case.
     */
    private static final int KB_SAFE_DPI = 190;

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
                return; // our own screen is the manual control surface
            }
            if (watched.contains(usageFg)) {
                holdRestoreUntil = 0;
                restoreCandidateAt = 0;
                if (s.imeVisible && Prefs.kbLiftFor(this, usageFg)
                        && keyboardNeedsLift(usageFg)) {
                    pauseForKeyboard();
                } else {
                    unpauseAndApply(usageFg);
                }
                return;
            }
            if (!"".equals(usageFg) && Prefs.isTransientSurface(usageFg)
                    && Prefs.autoShrunk(this)) {
                restoreCandidateAt = 0;
                return; // media-output picker etc. - the app returns after
            }
            // Home, or a non-watched app.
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
                Log.d(TAG, "-> own app, no action");
                return; // our own screen is the manual control surface
            }
            if (eff != null && watched.contains(eff)) {
                holdRestoreUntil = 0; // launch confirmed, grace no longer needed
                restoreCandidateAt = 0;
                if (s.imeVisible && Prefs.kbLiftFor(this, eff)
                        && keyboardNeedsLift(eff)) {
                    Log.d(TAG, "-> watched active + ime: keyboard lift");
                    pauseForKeyboard();
                } else {
                    Log.d(TAG, "-> watched active: apply " + eff);
                    unpauseAndApply(eff);
                }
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
            unpauseAndApply(pkg);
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

    /**
     * Full-size typing: lift the auto shrink while the keyboard is up so it
     * lays out in its watch bucket (very low dpi makes the screen report
     * phone/tablet widths and the keyboard's gestures break). The shrink
     * stays logically active - autoPkg/appliedDpi are kept - and comes back
     * in unpauseAndApply() when the keyboard hides. Manual shrinks are left
     * alone (invariant 5).
     */
    private void pauseForKeyboard() {
        if (!Prefs.autoShrunk(this) || Prefs.kbPaused(this)) {
            return; // nothing to lift, or already lifted
        }
        if (Density.reset()) {
            Prefs.setKbPaused(this, true);
            markChanged();
        }
    }

    /**
     * Only lift for the keyboard when the app is shrunk small enough that the
     * watch keyboard would otherwise fall into a broken layout. Above the
     * threshold the keyboard is fine as-is, so we leave density locked and the
     * app never resizes mid-typing.
     */
    private boolean keyboardNeedsLift(String pkg) {
        return Prefs.dpiFor(this, pkg) < KB_SAFE_DPI;
    }

    /** Start the cooldown that ignores the reconfiguration our change causes. */
    private void markChanged() {
        suppressUntil = SystemClock.uptimeMillis() + COOLDOWN_MS;
    }

    /** Undo a keyboard pause if one is in effect, then shrink for pkg. */
    private void unpauseAndApply(String pkg) {
        if (Prefs.kbPaused(this)) {
            Prefs.setKbPaused(this, false);
            // The applied markers still describe the lifted shrink, which
            // would make applyFor() think it is already in effect.
            Prefs.setAppliedDpi(this, -1);
        }
        applyFor(pkg);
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
        // If the shrink was lifted for the keyboard, density is already at
        // stock and reset() is a harmless no-op; the flags still need clearing.
        if (Density.reset()) {
            Prefs.setAutoShrunk(this, false);
            Prefs.setAutoPkg(this, "");
            Prefs.setAppliedDpi(this, -1);
            Prefs.setKbPaused(this, false);
            markChanged();
            Log.d(TAG, "RESTORE density to stock");
        }
    }

    /** Don't strand the watch at 140 dpi if the service is turned off. */
    @Override
    public boolean onUnbind(Intent intent) {
        handler.removeCallbacks(this);
        if (heartbeat != null) {
            handler.removeCallbacks(heartbeat);
        }
        restoreIfAuto();
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt.
    }
}
