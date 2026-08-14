package com.dt.toggle;

/**
 * Slow periodic rescan, independent of accessibility events.
 *
 * Exists because One UI Watch does NOT emit any accessibility event when an
 * already-cached task is brought back to the foreground - cold starts fire
 * TYPE_WINDOW_STATE_CHANGED, warm resumes can be completely silent. A purely
 * event-driven service misses those (no shrink on warm open, and the mirror
 * case on exit). The heartbeat guarantees the window scan runs within a few
 * seconds regardless; events remain the fast path.
 *
 * Named top-level class - no anonymous classes in this project (CLAUDE.md).
 */
public class Heartbeat implements Runnable {

    private final WatchService svc;

    public Heartbeat(WatchService svc) {
        this.svc = svc;
    }

    @Override
    public void run() {
        svc.heartbeatTick();
    }
}
