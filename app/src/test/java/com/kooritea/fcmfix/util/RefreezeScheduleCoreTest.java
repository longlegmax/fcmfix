package com.kooritea.fcmfix.util;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RefreezeScheduleCoreTest {

    private static final class FakeTask {
        final String key;
        final Runnable runnable;
        final long delaySeconds;
        boolean cancelled;

        FakeTask(String key, Runnable runnable, long delaySeconds) {
            this.key = key;
            this.runnable = runnable;
            this.delaySeconds = delaySeconds;
        }
    }

    private static final class FakeFuture implements ScheduledFuture<Object> {
        private final FakeTask task;

        FakeFuture(FakeTask task) {
            this.task = task;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return task.delaySeconds;
        }

        @Override
        public int compareTo(Delayed o) {
            return 0;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            task.cancelled = true;
            return true;
        }

        @Override
        public boolean isCancelled() {
            return task.cancelled;
        }

        @Override
        public boolean isDone() {
            return false;
        }

        @Override
        public Object get() {
            return null;
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return null;
        }
    }

    @Test
    public void consecutivePush_preservesOriginalSnapshotAndIgnoresStaleTimer() {
        List<FakeTask> scheduledTasks = new ArrayList<>();
        List<String> refrozenSnapshots = new ArrayList<>();
        AtomicBoolean inForeground = new AtomicBoolean(false);

        RefreezeScheduleCore<String> core = new RefreezeScheduleCore<>(
                (key, task, delay, unit) -> {
                    FakeTask fake = new FakeTask(key, task, unit.toSeconds(delay));
                    scheduledTasks.add(fake);
                    return new FakeFuture(fake);
                },
                new RefreezeScheduleCore.RefreezeHandler<String>() {
                    @Override
                    public boolean isInForeground(String key) {
                        return inForeground.get();
                    }

                    @Override
                    public void onRefreeze(String key, String snapshot) {
                        refrozenSnapshots.add(key + "=" + snapshot);
                    }

                    @Override
                    public void onSkipForeground(String key, String snapshot) {
                    }
                }
        );

        String key = "0:com.example.chat";
        core.scheduleOrExtend(key, "DISABLED_USER", 20);
        assertTrue(core.hasPending(key));
        assertEquals(1, scheduledTasks.size());

        // Second push arrives before 20s expires: must extend timer and NOT overwrite initial snapshot.
        assertTrue(core.extendIfPending(key, 20));
        assertEquals(2, scheduledTasks.size());
        assertTrue(scheduledTasks.get(0).cancelled);

        // Even if the stale first task somehow executes, generation check must ignore it.
        scheduledTasks.get(0).runnable.run();
        assertTrue(refrozenSnapshots.isEmpty());
        assertTrue(core.hasPending(key));

        // Even if scheduleOrExtend is called with a different snapshot while pending, original snapshot wins.
        core.scheduleOrExtend(key, "ENABLED", 25);
        assertEquals(3, scheduledTasks.size());
        assertEquals(25L, scheduledTasks.get(2).delaySeconds);

        scheduledTasks.get(2).runnable.run();
        assertEquals(1, refrozenSnapshots.size());
        assertEquals("0:com.example.chat=DISABLED_USER", refrozenSnapshots.get(0));
        assertFalse(core.hasPending(key));
    }

    @Test
    public void foregroundApp_skipsRefreezeAndClearsPending() {
        List<FakeTask> scheduledTasks = new ArrayList<>();
        List<String> refrozen = new ArrayList<>();
        List<String> skipped = new ArrayList<>();

        RefreezeScheduleCore<String> core = new RefreezeScheduleCore<>(
                (key, task, delay, unit) -> {
                    FakeTask fake = new FakeTask(key, task, unit.toSeconds(delay));
                    scheduledTasks.add(fake);
                    return new FakeFuture(fake);
                },
                new RefreezeScheduleCore.RefreezeHandler<String>() {
                    @Override
                    public boolean isInForeground(String key) {
                        return true;
                    }

                    @Override
                    public void onRefreeze(String key, String snapshot) {
                        refrozen.add(key);
                    }

                    @Override
                    public void onSkipForeground(String key, String snapshot) {
                        skipped.add(key + ":" + snapshot);
                    }
                }
        );

        String key = "0:com.example.chat";
        core.scheduleOrExtend(key, "HIDDEN", 15);
        scheduledTasks.get(0).runnable.run();

        assertTrue(refrozen.isEmpty());
        assertEquals(1, skipped.size());
        assertEquals("0:com.example.chat:HIDDEN", skipped.get(0));
        assertFalse(core.hasPending(key));
    }

    @Test
    public void clear_cancelsPendingTaskAndPreventsRefreeze() {
        List<FakeTask> scheduledTasks = new ArrayList<>();
        List<String> refrozen = new ArrayList<>();

        RefreezeScheduleCore<String> core = new RefreezeScheduleCore<>(
                (key, task, delay, unit) -> {
                    FakeTask fake = new FakeTask(key, task, unit.toSeconds(delay));
                    scheduledTasks.add(fake);
                    return new FakeFuture(fake);
                },
                new RefreezeScheduleCore.RefreezeHandler<String>() {
                    @Override
                    public boolean isInForeground(String key) {
                        return false;
                    }

                    @Override
                    public void onRefreeze(String key, String snapshot) {
                        refrozen.add(key + "=" + snapshot);
                    }

                    @Override
                    public void onSkipForeground(String key, String snapshot) {
                    }
                }
        );

        String key = "0:ch.protonmail.android";
        assertFalse(core.clear(key));

        core.scheduleOrExtend(key, "DISABLED_USER", 20);
        assertTrue(core.hasPending(key));
        assertTrue(core.clear(key));
        assertFalse(core.hasPending(key));
        assertTrue(scheduledTasks.get(0).cancelled);

        // Even if the cancelled timer fires later, cleared entry must not refreeze.
        scheduledTasks.get(0).runnable.run();
        assertTrue(refrozen.isEmpty());
        assertFalse(core.clear(key));
    }
}
