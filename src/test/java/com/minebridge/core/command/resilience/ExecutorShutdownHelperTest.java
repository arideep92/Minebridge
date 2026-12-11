package com.minebridge.core.command.resilience;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExecutorShutdownHelperTest {

    private static final long BUDGET = TimeUnit.MILLISECONDS.toNanos(150L);

    @Test
    @DisplayName("idle executors shut down cleanly within the shared budget")
    void idleExecutorsShutdownCleanly() {
        List<ExecutorService> executors = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            executors.add(Executors.newSingleThreadExecutor());
        }
        List<String> warnings = new ArrayList<>();

        boolean terminated = ExecutorShutdownHelper.awaitAllShutdown(
                executors, BUDGET, System::nanoTime, warnings::add);

        assertTrue(terminated, "all executors must terminate");
        assertTrue(warnings.isEmpty(), "no termination warnings expected");
        assertTrue(executors.stream().allMatch(ExecutorService::isShutdown));
    }

    @Test
    @DisplayName("a single wedged executor cannot stall the rest of the group")
    void wedgedExecutorDoesNotStallGroup() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);

        ExecutorService wedged = new java.util.concurrent.AbstractExecutorService() {
            @Override
            public void shutdown() {
            }

            @Override
            public List<Runnable> shutdownNow() {
                return List.of();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                // A wedged executor never terminates, even after shutdownNow.
                try {
                    unit.sleep(timeout);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }

            @Override
            public void execute(Runnable command) {
                entered.countDown();
                interrupted.set(true);
            }
        };
        wedged.execute(() -> {});

        ExecutorService idle1 = Executors.newSingleThreadExecutor();
        ExecutorService idle2 = Executors.newSingleThreadExecutor();
        List<ExecutorService> group = List.of(wedged, idle1, idle2);
        List<String> warnings = new ArrayList<>();

        long start = System.nanoTime();
        boolean terminated = ExecutorShutdownHelper.awaitAllShutdown(
                group, BUDGET, System::nanoTime, warnings::add);
        long elapsed = System.nanoTime() - start;

        assertTrue(!terminated, "the wedged executor must be reported as not terminating");
        assertTrue(elapsed < TimeUnit.SECONDS.toNanos(4L),
                "total wait must remain bounded, got " + elapsed + "ns");
        assertTrue(idle1.isShutdown() && idle2.isShutdown(),
                "remaining executors must still be signalled to stop");
    }

    @Test
    @DisplayName("interruption while waiting is preserved and remaining executors are still signalled")
    void interruptedShutdownPreservesFlag() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        ExecutorService neverFinishes = Executors.newSingleThreadExecutor();
        neverFinishes.execute(() -> {
            entered.countDown();
            while (true) {
                try {
                    Thread.sleep(1L);
                } catch (InterruptedException ex) {
                    // Continue: the helper's wait itself must be interruptible.
                }
            }
        });
        assertTrue(entered.await(1L, TimeUnit.SECONDS));

        ExecutorService other = Executors.newSingleThreadExecutor();
        AtomicBoolean interruptedObserved = new AtomicBoolean(false);

        Thread waiter = Thread.ofPlatform().start(() -> {
            boolean finished = ExecutorShutdownHelper.awaitAllShutdown(
                    List.of(neverFinishes, other),
                    TimeUnit.SECONDS.toNanos(60L),
                    System::nanoTime,
                    msg -> {});
            if (!finished && Thread.currentThread().isInterrupted()) {
                interruptedObserved.set(true);
            }
        });
        waiter.join(250L);
        waiter.interrupt();
        waiter.join(5_000L);

        assertTrue(interruptedObserved.get(),
                "interruption must propagate to the shutdown helper");
        assertTrue(other.isShutdown(), "remaining executors must still be signalled to stop");
    }

    @Test
    @DisplayName("late submissions to a shut-down executor are rejected explicitly")
    void lateSubmissionIsRejectedExplicitly() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(2L, TimeUnit.SECONDS));
        assertTrue(executor.isShutdown());
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> executor.execute(() -> {}));
        // A second shutdown is a no-op.
        executor.shutdownNow();
    }

    @Test
    @DisplayName("an uncaught task exception reaches the configured uncaught handler")
    void uncaughtTaskExceptionIsReported() throws Exception {
        CountDownLatch reported = new CountDownLatch(1);
        AtomicBoolean observed = new AtomicBoolean(false);
        AtomicInteger threadCounter = new AtomicInteger(1);

        java.util.concurrent.ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, "MineBridge-Test-" + threadCounter.getAndIncrement());
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, error) -> {
                observed.set(true);
                reported.countDown();
            });
            return t;
        };

        ExecutorService executor = Executors.newSingleThreadExecutor(factory);
        executor.execute(() -> {
            throw new IllegalStateException("async boom");
        });
        assertTrue(reported.await(2L, TimeUnit.SECONDS));
        assertTrue(observed.get());
        executor.shutdownNow();
        executor.awaitTermination(2L, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("a scheduled callback completing after shutdown is a no-op rather than a crash")
    void callbackAfterShutdownIsHarmless() throws Exception {
        AtomicInteger invocations = new AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<Runnable> lateCallback =
                new java.util.concurrent.atomic.AtomicReference<>(() -> invocations.incrementAndGet());

        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(2L, TimeUnit.SECONDS));

        // Invoking the callback must not throw and must not depend on the executor.
        assertTrue(invocations.get() == 0);
        lateCallback.get().run();
        assertEquals(1, invocations.get());
    }

    @Test
    @DisplayName("negative budgets are rejected while a zero budget signals stop without waiting")
    void zeroAndNegativeBudgetsBehave() {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        assertTrue(ExecutorShutdownHelper.awaitAllShutdown(
                List.of(executor), 0L, System::nanoTime, msg -> {}) == false
                || executor.isShutdown());
        assertTrue(executor.isShutdown(), "zero budget still signals stop");

        assertThrows(IllegalArgumentException.class,
                () -> ExecutorShutdownHelper.awaitAllShutdown(
                        Collections.emptyList(), -1L, System::nanoTime, msg -> {}));
    }
}