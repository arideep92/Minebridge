package com.minebridge.core.command.sync;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongUnaryOperator;

/**
 * Schedules exponential-backoff retries with jitter for per-scope synchronization failures.
 */
public final class SyncRetryScheduler {

    private static final long DEFAULT_BASE_DELAY_MS = 5_000L;
    private static final long DEFAULT_MAX_DELAY_MS = 120_000L;

    private final ScheduledExecutorService executor;
    private final long baseDelayMs;
    private final long maxDelayMs;
    private final LongUnaryOperator jitterProvider;
    private final Map<ScopeKey, ScheduledFuture<?>> pendingRetries = new ConcurrentHashMap<>();
    private volatile boolean stopped;

    public SyncRetryScheduler(ScheduledExecutorService executor) {
        this(
                executor,
                DEFAULT_BASE_DELAY_MS,
                DEFAULT_MAX_DELAY_MS,
                bound -> bound <= 0L ? 0L : ThreadLocalRandom.current().nextLong(bound + 1L));
    }

    public SyncRetryScheduler(
            ScheduledExecutorService executor,
            long baseDelayMs,
            long maxDelayMs,
            LongUnaryOperator jitterProvider) {
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        if (baseDelayMs <= 0L || maxDelayMs < baseDelayMs) {
            throw new IllegalArgumentException("Invalid retry delay bounds");
        }
        this.baseDelayMs = baseDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.jitterProvider = Objects.requireNonNull(jitterProvider, "jitterProvider must not be null");
    }

    public long computeDelayMillis(int attempt, long minimumFloorMs) {
        int clampedAttempt = Math.min(Math.max(0, attempt), 16);
        long expDelay = baseDelayMs * (1L << clampedAttempt);
        long capped = Math.min(maxDelayMs, expDelay < 0L ? maxDelayMs : expDelay);
        long jitter = jitterProvider.applyAsLong(Math.max(1L, capped / 4L));
        long total = Math.min(maxDelayMs, capped + Math.max(0L, jitter));
        return Math.max(minimumFloorMs, total);
    }

    public boolean schedule(ScopeKey scope, int attempt, long minimumFloorMs, Runnable task) {
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(task, "task must not be null");
        if (stopped) {
            return false;
        }
        long delayMs = computeDelayMillis(attempt, minimumFloorMs);
        cancel(scope);
        if (stopped) {
            return false;
        }
        ScheduledFuture<?> future = executor.schedule(() -> {
            pendingRetries.remove(scope);
            if (!stopped) {
                task.run();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> prev = pendingRetries.put(scope, future);
        if (prev != null && prev != future) {
            prev.cancel(false);
        }
        if (stopped) {
            future.cancel(false);
            pendingRetries.remove(scope, future);
            return false;
        }
        return true;
    }

    public void cancel(ScopeKey scope) {
        ScheduledFuture<?> existing = pendingRetries.remove(scope);
        if (existing != null) {
            existing.cancel(false);
        }
    }

    public void cancelAllAndStop() {
        stopped = true;
        for (ScopeKey scope : pendingRetries.keySet()) {
            cancel(scope);
        }
    }

    public int getPendingCount() {
        return pendingRetries.size();
    }
}
