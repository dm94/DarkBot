package com.github.manolo8.darkbot.core.manager;

import eu.darkbot.api.API;
import org.jetbrains.annotations.Nullable;

/**
 * Serializes game-ui actions between features (modules, behaviours & tasks). An
 * action is skipped
 * when another feature is acting, never queued; bot-internal code doesn't take
 * part in the lock.
 * A feature that keeps renewing its own hold is forced to yield after a while
 * when another feature
 * is waiting, so it can't monopolize the ui.
 */
public class UiLockManager implements API.Singleton {

    public enum Action {
        VISIBILITY(1000),
        CLICK(400),
        KEY(300);

        private final long holdMillis;

        Action(long holdMillis) {
            this.holdMillis = holdMillis;
        }

        public long getHoldMillis() {
            return holdMillis;
        }
    }

    private static final long NO_CONTENTION = Long.MIN_VALUE;

    private static final long MAX_CONTINUOUS_HOLD_MILLIS = 30_000;
    private static final long YIELD_COOLDOWN_MILLIS = 30_000;
    private static final long CONTENTION_MEMORY_MILLIS = 10_000;

    private static final UiLockManager INSTANCE = new UiLockManager();

    private final ThreadLocal<Scope> scope = new ThreadLocal<>();

    private long lockedUntil;
    private long holdStart;
    private long yieldedUntil;
    private long lastContention = NO_CONTENTION;
    private @Nullable Object holder;
    private @Nullable Object yieldedFeature;

    public static UiLockManager getInstance() {
        return INSTANCE;
    }

    public static boolean tryAcquire(Action action) {
        return getInstance().acquire(action);
    }

    public static boolean run(Action action, Runnable operation) {
        return getInstance().execute(action, operation);
    }

    public static void forgetFeature(@Nullable Object feature) {
        if (feature != null) {
            getInstance().forget(feature);
        }
    }

    public Scope enterFeature(Object feature) {
        Scope next = new Scope(feature, scope.get());
        scope.set(next);
        return next;
    }

    public @Nullable Object getCurrentFeature() {
        Scope current = scope.get();
        return current == null ? null : current.feature;
    }

    public boolean execute(Action action, Runnable operation) {
        if (!acquire(action)) {
            return false;
        }
        operation.run();
        return true;
    }

    public boolean acquire(Action action) {
        Scope current = scope.get();
        if (current == null) {
            return true;
        }

        long now = System.nanoTime();
        synchronized (this) {
            if (yieldedFeature == current.feature && now - yieldedUntil < 0)
                return false;

            if (isLocked(now) && holder != current.feature) {
                lastContention = now;
                return false;
            }

            if (holder != current.feature || !isLocked(now)) {
                holdStart = now;
            }

            if (now - holdStart >= MAX_CONTINUOUS_HOLD_MILLIS * 1_000_000L && recentlyContended(now)) {
                yieldLock(current.feature, now);
                return false;
            }

            holder = current.feature;
            lockedUntil = Math.max(lockedUntil, now + action.getHoldMillis() * 1_000_000L);
            return true;
        }
    }

    public void forget(Object feature) {
        synchronized (this) {
            if (holder == feature) {
                unlock();
            }
            if (yieldedFeature == feature) {
                yieldedFeature = null;
                yieldedUntil = 0;
            }
        }
    }

    private boolean recentlyContended(long now) {
        return lastContention != NO_CONTENTION &&
                now - lastContention < CONTENTION_MEMORY_MILLIS * 1_000_000L;
    }

    private void yieldLock(Object feature, long now) {
        unlock();
        yieldedFeature = feature;
        yieldedUntil = now + YIELD_COOLDOWN_MILLIS * 1_000_000L;
    }

    private boolean isLocked(long now) {
        return holder != null && now - lockedUntil < 0;
    }

    private void unlock() {
        lockedUntil = 0;
        holdStart = 0;
        holder = null;
    }

    public final class Scope implements AutoCloseable {
        private final Object feature;
        private final @Nullable Scope parent;
        private boolean closed;

        private Scope(Object feature, @Nullable Scope parent) {
            this.feature = feature;
            this.parent = parent;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (parent == null) {
                scope.remove();
            } else {
                scope.set(parent);
            }
        }
    }
}
