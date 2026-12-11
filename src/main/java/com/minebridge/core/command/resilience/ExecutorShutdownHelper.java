package com.minebridge.core.command.resilience;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Deterministic, bounded shutdown helper for Core-owned executors.
 *
 * <p>The whole drain of a group of executors shares one wall-clock deadline rather than a
 * per-executor budget. This prevents N executors from multiplying the worst-case wait when
 * one of them does not terminate, and lets a caller finish disabling services even if a
 * single executor is wedged.
 *
 * <p>{@link #awaitAllShutdown} never throws; it always restores the calling thread's
 * interruption flag if a wait was interrupted.
 */
public final class ExecutorShutdownHelper {

    /** Total per-group wait ceiling in milliseconds, bounded by the caller's grace period. */
    public static final long DEFAULT_TOTAL_WAIT_MILLIS = 1_000L;

    private ExecutorShutdownHelper() {
    }

    /**
     * Shuts down every executor and waits for termination up to {@code timeoutNanos} total,
     * shared across the group. Executors are always signalled to stop even when the budget
     * has been exhausted. Any {@link InterruptedException} stops further waiting and is
     * recorded by re-interrupting the calling thread.
     *
     * @param executors   the executors to shut down; must not be {@code null}
     * @param timeoutNanos total wall-clock budget in nanoseconds; non-negative
     * @param nanoTimeSource monotonic clock source; must not be {@code null}
     * @param warnLogger  logger for executors that fail to terminate; must not be {@code null}
     * @return {@code true} if every executor terminated within the budget, else {@code false}
     */
    public static boolean awaitAllShutdown(
            Iterable<? extends ExecutorService> executors,
            long timeoutNanos,
            LongSupplier nanoTimeSource,
            Consumer<String> warnLogger) {
        Objects.requireNonNull(executors, "executors must not be null");
        Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
        Objects.requireNonNull(warnLogger, "warnLogger must not be null");
        if (timeoutNanos < 0L) {
            throw new IllegalArgumentException("timeoutNanos must not be negative");
        }

        final long deadline = nanoTimeSource.getAsLong() + timeoutNanos;
        boolean allTerminated = true;
        boolean interrupted = false;

        for (ExecutorService executor : executors) {
            try {
                executor.shutdownNow();
            } catch (RuntimeException ex) {
                warnLogger.accept("Error shutting down an executor: " + ex.getMessage());
            }
            if (interrupted) {
                continue;
            }
            long remaining = deadline - nanoTimeSource.getAsLong();
            if (remaining <= 0L) {
                allTerminated = false;
                continue;
            }
            try {
                if (!executor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                    warnLogger.accept("Executor did not terminate within the shared shutdown budget");
                    allTerminated = false;
                }
            } catch (InterruptedException ex) {
                // Preserve the caller's interrupt status while still signalling remaining
                // executors to stop, then stop waiting.
                Thread.currentThread().interrupt();
                interrupted = true;
                allTerminated = false;
            }
        }

        // Signal anything not yet signalled when interrupted mid-loop.
        if (interrupted) {
            for (ExecutorService executor : executors) {
                try {
                    executor.shutdownNow();
                } catch (RuntimeException ignored) {
                    // Best-effort during interrupted shutdown.
                }
            }
        }

        return allTerminated;
    }
}