package com.kooritea.fcmfix.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe per-key state machine managing temporary unfreeze snapshots, debounce timers,
 * generation checks, and foreground-guarded delayed re-freezing.
 *
 * Locking discipline: callers must acquire the per-key external lock before invoking methods here,
 * and DelayScheduler must invoke the scheduled Runnable under the same per-key external lock.
 */
public final class RefreezeScheduleCore<S> {

    public interface DelayScheduler {
        ScheduledFuture<?> schedule(String key, Runnable task, long delaySeconds, TimeUnit unit);
    }

    public interface RefreezeHandler<S> {
        boolean isInForeground(String key);

        void onRefreeze(String key, S snapshot);

        void onSkipForeground(String key, S snapshot);
    }

    private static final class PendingEntry<S> {
        final S originalSnapshot;
        long generation;
        ScheduledFuture<?> future;

        PendingEntry(S originalSnapshot) {
            this.originalSnapshot = originalSnapshot;
            this.generation = 0L;
        }
    }

    private final Map<String, PendingEntry<S>> pendingMap = new ConcurrentHashMap<>();
    private final DelayScheduler scheduler;
    private final RefreezeHandler<S> handler;

    public RefreezeScheduleCore(DelayScheduler scheduler, RefreezeHandler<S> handler) {
        this.scheduler = scheduler;
        this.handler = handler;
    }

    public boolean hasPending(String key) {
        return pendingMap.containsKey(key);
    }

    /**
     * Records the initial snapshot if none is pending, or preserves the existing initial snapshot
     * across consecutive pushes, then (re-)schedules delayed re-freeze after delaySeconds.
     */
    public void scheduleOrExtend(String key, S currentSnapshotIfNew, int delaySeconds) {
        int clampedDelay = FcmFixConfig.clampRefreezeDelaySeconds(delaySeconds);
        pendingMap.compute(key, (k, existing) -> {
            PendingEntry<S> entry = existing != null ? existing : new PendingEntry<>(currentSnapshotIfNew);
            rescheduleEntry(k, entry, clampedDelay);
            return entry;
        });
    }

    /**
     * Extends an existing pending re-freeze timer when a subsequent push arrives while already unfrozen.
     * Returns true if a pending entry existed and was extended.
     */
    public boolean extendIfPending(String key, int delaySeconds) {
        int clampedDelay = FcmFixConfig.clampRefreezeDelaySeconds(delaySeconds);
        final boolean[] extended = {false};
        pendingMap.computeIfPresent(key, (k, entry) -> {
            rescheduleEntry(k, entry, clampedDelay);
            extended[0] = true;
            return entry;
        });
        return extended[0];
    }

    private void rescheduleEntry(String key, PendingEntry<S> entry, int clampedDelay) {
        if (entry.future != null) {
            entry.future.cancel(false);
        }
        entry.generation++;
        final long myGeneration = entry.generation;
        entry.future = scheduler.schedule(
                key,
                () -> executeIfCurrent(key, entry, myGeneration),
                clampedDelay,
                TimeUnit.SECONDS
        );
    }

    /**
     * Cancels any pending delayed re-freeze for key and returns true if an entry existed.
     */
    public boolean clear(String key) {
        PendingEntry<S> removed = pendingMap.remove(key);
        if (removed != null && removed.future != null) {
            removed.future.cancel(false);
        }
        return removed != null;
    }

    private void executeIfCurrent(String key, PendingEntry<S> entry, long expectedGeneration) {
        final boolean[] shouldRun = {false};
        pendingMap.computeIfPresent(key, (k, current) -> {
            if (current == entry && current.generation == expectedGeneration) {
                shouldRun[0] = true;
                return null;
            }
            return current;
        });
        if (!shouldRun[0]) {
            return;
        }
        if (handler.isInForeground(key)) {
            handler.onSkipForeground(key, entry.originalSnapshot);
            return;
        }
        handler.onRefreeze(key, entry.originalSnapshot);
    }
}
