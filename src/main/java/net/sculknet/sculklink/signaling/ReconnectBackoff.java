package net.sculknet.sculklink.signaling;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class ReconnectBackoff {
    private final ScheduledExecutorService executor;
    private final long initialDelayMs;
    private final long maxDelayMs;
    private long nextDelayMs;
    private ScheduledFuture<?> pendingTask;

    ReconnectBackoff(ScheduledExecutorService executor, long initialDelayMs, long maxDelayMs) {
        this.executor = executor;
        this.initialDelayMs = initialDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.nextDelayMs = initialDelayMs;
    }

    synchronized void schedule(Runnable task) {
        if (pendingTask != null && !pendingTask.isDone()) {
            return;
        }
        long delay = nextDelayMs;
        nextDelayMs = Math.min(maxDelayMs, nextDelayMs * 2);
        pendingTask = executor.schedule(task, delay, TimeUnit.MILLISECONDS);
    }

    synchronized void reset() {
        nextDelayMs = initialDelayMs;
    }

    synchronized void cancel() {
        if (pendingTask != null) {
            pendingTask.cancel(false);
            pendingTask = null;
        }
    }
}
