package com.minebridge.core.command.resilience;

import com.minebridge.core.command.component.CoreComponentRegistry;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.sync.CoreCommandRegistry;
import com.minebridge.core.command.sync.ScopeSyncCoordinator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Coordinates the deterministic 8-step shutdown sequence across dispatch gates, command
 * registry, sync coordinator, extension disable callbacks, Core executors, and JDA resources.
 */
public final class CoreShutdownCoordinator {

    public static final long DEFAULT_GRACE_PERIOD_NANOS = 5_000_000_000L;

    public interface ExtensionDisableCallback {
        void disable(String extensionId);
    }

    private final CoreCommandRegistry registry;
    private volatile CoreComponentRegistry componentRegistry;
    private final ScopeSyncCoordinator syncCoordinator;
    private final Map<String, ExtensionDispatchGate> gates;
    private final ExtensionHealthMonitor healthMonitor;
    private final CoreMetricsRecorder metrics;
    private final List<ExecutorService> executors;
    private final Runnable jdaShutdownAction;
    private final long gracePeriodNanos;
    private final LongSupplier nanoTimeSource;
    private final Consumer<String> warnLogger;

    public CoreShutdownCoordinator(
            CoreCommandRegistry registry,
            ScopeSyncCoordinator syncCoordinator,
            Map<String, ExtensionDispatchGate> gates,
            ExtensionHealthMonitor healthMonitor,
            CoreMetricsRecorder metrics,
            List<ExecutorService> executors,
            Runnable jdaShutdownAction,
            long gracePeriodNanos,
            LongSupplier nanoTimeSource,
            Consumer<String> warnLogger) {
        this.registry = Objects.requireNonNull(registry, "registry must not be null");
        this.syncCoordinator = Objects.requireNonNull(syncCoordinator, "syncCoordinator must not be null");
        this.gates = Objects.requireNonNull(gates, "gates must not be null");
        this.healthMonitor = Objects.requireNonNull(healthMonitor, "healthMonitor must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.executors = List.copyOf(Objects.requireNonNull(executors, "executors must not be null"));
        this.jdaShutdownAction = Objects.requireNonNull(jdaShutdownAction, "jdaShutdownAction must not be null");
        if (gracePeriodNanos < 0L) {
            throw new IllegalArgumentException("gracePeriodNanos must not be negative");
        }
        this.gracePeriodNanos = gracePeriodNanos;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
        this.warnLogger = Objects.requireNonNull(warnLogger, "warnLogger must not be null");
    }

    public void setComponentRegistry(CoreComponentRegistry componentRegistry) {
        this.componentRegistry = componentRegistry;
    }

    public Map<String, Integer> shutdown(
            List<String> extensionOrder,
            ExtensionDisableCallback disableCallback,
            Runnable detachAndCancelStragglers) {
        Objects.requireNonNull(extensionOrder, "extensionOrder must not be null");
        Objects.requireNonNull(disableCallback, "disableCallback must not be null");
        Objects.requireNonNull(detachAndCancelStragglers, "detachAndCancelStragglers must not be null");

        long drainStartNanos = nanoTimeSource.getAsLong();

        // 1. Close all extension admission gates.
        for (ExtensionDispatchGate gate : gates.values()) {
            gate.beginDisable();
        }

        // 2. Reject new registrar mutations and 3. Stop synchronization scheduling / cancel retries.
        registry.beginShutdown();
        CoreComponentRegistry compReg = this.componentRegistry;
        if (compReg != null) {
            compReg.beginShutdown();
        }
        syncCoordinator.stop();

        // 4. Drain all active handlers against one shared wall-clock deadline.
        long sharedDeadlineNanos = drainStartNanos + gracePeriodNanos;
        for (ExtensionDispatchGate gate : gates.values()) {
            long remaining = sharedDeadlineNanos - nanoTimeSource.getAsLong();
            if (remaining <= 0L) {
                break;
            }
            try {
                gate.awaitDrain(remaining);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        long drainDurationNanos = Math.max(0L, nanoTimeSource.getAsLong() - drainStartNanos);

        // Record any stragglers remaining after the shared grace period.
        Map<String, Integer> stragglers = new LinkedHashMap<>();
        for (Map.Entry<String, ExtensionDispatchGate> entry : gates.entrySet()) {
            ExtensionDispatchGate gate = entry.getValue();
            int remaining = gate.getSlashInFlight() + gate.getAutocompleteInFlight();
            if (remaining > 0) {
                stragglers.put(entry.getKey(), remaining);
            }
        }

        // 5. Detach observation and attempt best-effort cancellation of stragglers BEFORE disable callbacks.
        detachAndCancelStragglers.run();

        // 6. Invoke extension disable callbacks and clear local command registrations.
        List<String> extDisableFailures = new ArrayList<>();
        for (String extensionId : new ArrayList<>(extensionOrder)) {
            try {
                disableCallback.disable(extensionId);
            } catch (Throwable t) {
                metrics.recordLifecycleFailure(extensionId);
                // Report with the full stack trace, not just the message.
                extDisableFailures.add(
                        "[extensionId=" + extensionId + " stage=DISABLE"
                        + " category=EXTENSION_FAILURE] Threw during disable: "
                        + DiagnosticContext.redactedStackTrace(t));
            }
            healthMonitor.recordDisable(extensionId);
            ExtensionDispatchGate gate = gates.get(extensionId);
            if (gate != null) {
                gate.markDisabled();
            }
        }
        extDisableFailures.forEach(warnLogger);
        registry.clearAllOnShutdown();
        if (compReg != null) {
            compReg.clearAllOnShutdown();
        }

        // 7. Shut down Core executors against ONE shared wall-clock budget, then close JDA.
        //    A per-group deadline prevents N executors from multiplying the worst-case wait.
        long executorBudgetNanos = Math.min(
            gracePeriodNanos,
            TimeUnit.MILLISECONDS.toNanos(ExecutorShutdownHelper.DEFAULT_TOTAL_WAIT_MILLIS));
        boolean allExecutorsTerminated = ExecutorShutdownHelper.awaitAllShutdown(
            executors,
            executorBudgetNanos,
            nanoTimeSource,
            warnLogger);
        try {
            jdaShutdownAction.run();
        } catch (Throwable t) {
            warnLogger.accept("Error closing JDA resources during shutdown: " + t.getMessage());
        }

        // 8. Log incomplete shutdown diagnostics and record metrics.
        metrics.recordShutdownDrain(drainDurationNanos, stragglers);
        if (!stragglers.isEmpty()) {
            warnLogger.accept("Incomplete shutdown drain after grace period; stragglers by extension: " + stragglers);
        }
        if (!allExecutorsTerminated) {
            warnLogger.accept("Incomplete shutdown: at least one Core executor did not terminate within the budget");
        }

        return Collections.unmodifiableMap(stragglers);
    }
}
