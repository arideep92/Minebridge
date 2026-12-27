package com.minebridge.core.command.resilience;

import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded-cardinality Core metrics recorder.
 *
 * <p>Always records aggregate counters. Per-extension counters track at most
 * {@link #MAX_TRACKED_EXTENSIONS} extension IDs; additional extensions roll up into
 * {@link #OVERFLOW_EXTENSION_LABEL}. Never uses interaction IDs, guild IDs, or command
 * names as metric labels.
 */
public final class CoreMetricsRecorder {

    public static final int MAX_TRACKED_EXTENSIONS = 32;
    public static final String OVERFLOW_EXTENSION_LABEL = "_other";

    private final AtomicLong syncAttempts = new AtomicLong();
    private final AtomicLong syncRetries = new AtomicLong();
    private final AtomicLong dedupExhausted = new AtomicLong();
    private final AtomicLong dispatchRejectedBusy = new AtomicLong();
    private final AtomicLong dispatchRejectedUnavailable = new AtomicLong();
    private final AtomicLong handlerTimeouts = new AtomicLong();
    private final AtomicLong handlerFailures = new AtomicLong();
    private final AtomicLong deliveryFailures = new AtomicLong();
    private final AtomicLong lifecycleFailures = new AtomicLong();
    private final AtomicLong shutdownStragglers = new AtomicLong();
    private volatile long lastShutdownDrainNanos;

    private final Set<String> trackedExtensions = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> perExtensionHandlerTimeouts = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> perExtensionHandlerFailures = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> perExtensionDeliveryFailures = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> perExtensionLifecycleFailures = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> perExtensionShutdownStragglers = new ConcurrentHashMap<>();

    public String resolveExtensionLabel(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        if (trackedExtensions.contains(extensionId)) {
            return extensionId;
        }
        synchronized (trackedExtensions) {
            if (trackedExtensions.contains(extensionId)) {
                return extensionId;
            }
            if (trackedExtensions.size() < MAX_TRACKED_EXTENSIONS) {
                trackedExtensions.add(extensionId);
                return extensionId;
            }
            return OVERFLOW_EXTENSION_LABEL;
        }
    }

    public void recordSyncAttempt() {
        syncAttempts.incrementAndGet();
    }

    public void recordSyncRetry() {
        syncRetries.incrementAndGet();
    }

    public void recordDedupExhausted() {
        dedupExhausted.incrementAndGet();
    }

    public void recordDispatchRejected(ExtensionDispatchGate.RejectionReason reason) {
        if (reason == ExtensionDispatchGate.RejectionReason.BUSY) {
            dispatchRejectedBusy.incrementAndGet();
        } else if (reason == ExtensionDispatchGate.RejectionReason.UNAVAILABLE) {
            dispatchRejectedUnavailable.incrementAndGet();
        }
    }

    public void recordHandlerTimeout(String extensionId) {
        handlerTimeouts.incrementAndGet();
        incrementPerExtension(perExtensionHandlerTimeouts, extensionId);
    }

    public void recordHandlerFailure(String extensionId) {
        handlerFailures.incrementAndGet();
        incrementPerExtension(perExtensionHandlerFailures, extensionId);
    }

    public void recordDeliveryFailure(String extensionId, InteractionFailureReason reason) {
        deliveryFailures.incrementAndGet();
        incrementPerExtension(perExtensionDeliveryFailures, extensionId);
    }

    public void recordLifecycleFailure(String extensionId) {
        lifecycleFailures.incrementAndGet();
        incrementPerExtension(perExtensionLifecycleFailures, extensionId);
    }

    public void recordShutdownDrain(long durationNanos, Map<String, Integer> stragglersByExtension) {
        this.lastShutdownDrainNanos = Math.max(0L, durationNanos);
        if (stragglersByExtension != null) {
            for (Map.Entry<String, Integer> entry : stragglersByExtension.entrySet()) {
                int count = entry.getValue();
                if (count > 0) {
                    shutdownStragglers.addAndGet(count);
                    String label = resolveExtensionLabel(entry.getKey());
                    perExtensionShutdownStragglers
                            .computeIfAbsent(label, ignored -> new AtomicLong())
                            .addAndGet(count);
                }
            }
        }
    }

    private void incrementPerExtension(Map<String, AtomicLong> map, String extensionId) {
        String label = resolveExtensionLabel(extensionId);
        map.computeIfAbsent(label, ignored -> new AtomicLong()).incrementAndGet();
    }

    public long getSyncAttempts() { return syncAttempts.get(); }
    public long getSyncRetries() { return syncRetries.get(); }
    public long getDedupExhausted() { return dedupExhausted.get(); }
    public long getDispatchRejectedBusy() { return dispatchRejectedBusy.get(); }
    public long getDispatchRejectedUnavailable() { return dispatchRejectedUnavailable.get(); }
    public long getHandlerTimeouts() { return handlerTimeouts.get(); }
    public long getHandlerFailures() { return handlerFailures.get(); }
    public long getDeliveryFailures() { return deliveryFailures.get(); }
    public long getLifecycleFailures() { return lifecycleFailures.get(); }
    public long getShutdownStragglers() { return shutdownStragglers.get(); }
    public long getLastShutdownDrainNanos() { return lastShutdownDrainNanos; }

    public Set<String> getTrackedExtensions() {
        return Collections.unmodifiableSet(trackedExtensions);
    }

    public long getPerExtensionHandlerFailures(String label) {
        AtomicLong count = perExtensionHandlerFailures.get(label);
        return count != null ? count.get() : 0L;
    }

    public long getPerExtensionDeliveryFailures(String label) {
        AtomicLong count = perExtensionDeliveryFailures.get(label);
        return count != null ? count.get() : 0L;
    }

    public long getPerExtensionShutdownStragglers(String label) {
        AtomicLong count = perExtensionShutdownStragglers.get(label);
        return count != null ? count.get() : 0L;
    }

    public long getPerExtensionHandlerTimeouts(String label) {
        AtomicLong count = perExtensionHandlerTimeouts.get(label);
        return count != null ? count.get() : 0L;
    }

    public long getPerExtensionLifecycleFailures(String label) {
        AtomicLong count = perExtensionLifecycleFailures.get(label);
        return count != null ? count.get() : 0L;
    }
}
