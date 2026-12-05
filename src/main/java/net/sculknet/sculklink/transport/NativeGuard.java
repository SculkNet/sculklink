package net.sculknet.sculklink.transport;

import net.sculknet.sculklink.SculkLink;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Holds no lock during a native call, so a native callback cannot deadlock on it. */
final class NativeGuard {
    private final Executor executor;
    private final Runnable releaseAction;
    private int calls;
    private boolean releaseRequested;

    NativeGuard(Executor executor, Runnable releaseAction) {
        this.executor = executor;
        this.releaseAction = releaseAction;
    }

    synchronized boolean enter() {
        if (releaseRequested) {
            return false;
        }
        calls++;
        return true;
    }

    void exit() {
        boolean run;
        synchronized (this) {
            run = --calls == 0 && releaseRequested;
        }
        if (run) {
            submit();
        }
    }

    void release() {
        boolean run;
        synchronized (this) {
            if (releaseRequested) {
                return;
            }
            releaseRequested = true;
            run = calls == 0;
        }
        if (run) {
            submit();
        }
    }

    private void submit() {
        try {
            executor.execute(releaseAction);
        } catch (RejectedExecutionException e) {
            // The WebRTC manager shut down. The process frees the memory at exit.
            SculkLink.LOGGER.debug("Skipping a native release after shutdown");
        }
    }
}
