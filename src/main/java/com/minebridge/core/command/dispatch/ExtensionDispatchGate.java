package com.minebridge.core.command.dispatch;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-extension admission gate enforcing lifecycle state, generation matching, separate
 * slash/autocomplete concurrency limits, and bounded drain synchronization.
 */
public final class ExtensionDispatchGate {

    public static final int DEFAULT_MAX_CONCURRENT_SLASH = 8;
    public static final int DEFAULT_MAX_CONCURRENT_AUTOCOMPLETE = 8;

    public enum LifecycleState {
        ENABLED,
        RELOADING,
        DISABLING,
        DISABLED
    }

    public enum RejectionReason {
        NONE,
        UNAVAILABLE,
        BUSY
    }

    public static final class AdmissionPermit {
        private final ExtensionDispatchGate gate;
        private final boolean autocomplete;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private AdmissionPermit(ExtensionDispatchGate gate, boolean autocomplete) {
            this.gate = gate;
            this.autocomplete = autocomplete;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                gate.releaseSlot(autocomplete);
            }
        }
    }

    public record AdmissionResult(
            boolean admitted,
            RejectionReason rejectionReason,
            AdmissionPermit permit) {

        static AdmissionResult admitted(AdmissionPermit permit) {
            return new AdmissionResult(true, RejectionReason.NONE, permit);
        }

        static AdmissionResult rejected(RejectionReason reason) {
            return new AdmissionResult(false, reason, null);
        }
    }

    private final String extensionId;
    private final int maxConcurrentSlash;
    private final int maxConcurrentAutocomplete;
    private final Object lock = new Object();

    private LifecycleState state = LifecycleState.DISABLED;
    private long currentGeneration = 1L;
    private int slashInFlight;
    private int autocompleteInFlight;

    public ExtensionDispatchGate(String extensionId) {
        this(extensionId, DEFAULT_MAX_CONCURRENT_SLASH, DEFAULT_MAX_CONCURRENT_AUTOCOMPLETE);
    }

    public ExtensionDispatchGate(
            String extensionId, int maxConcurrentSlash, int maxConcurrentAutocomplete) {
        this.extensionId = Objects.requireNonNull(extensionId, "extensionId must not be null");
        if (maxConcurrentSlash <= 0 || maxConcurrentAutocomplete <= 0) {
            throw new IllegalArgumentException("Concurrency limits must be positive");
        }
        this.maxConcurrentSlash = maxConcurrentSlash;
        this.maxConcurrentAutocomplete = maxConcurrentAutocomplete;
    }

    public String getExtensionId() {
        return extensionId;
    }

    public long enable(long generation) {
        synchronized (lock) {
            this.currentGeneration = generation;
            this.state = LifecycleState.ENABLED;
            return this.currentGeneration;
        }
    }

    public long beginReload(long nextGeneration) {
        synchronized (lock) {
            this.state = LifecycleState.RELOADING;
            this.currentGeneration = nextGeneration;
            return this.currentGeneration;
        }
    }

    public void finishReload() {
        synchronized (lock) {
            if (this.state == LifecycleState.RELOADING) {
                this.state = LifecycleState.ENABLED;
            }
        }
    }

    public void rollbackReload(long previousGeneration) {
        synchronized (lock) {
            if (this.state == LifecycleState.RELOADING) {
                this.currentGeneration = previousGeneration;
                this.state = LifecycleState.ENABLED;
            }
        }
    }

    public long getCurrentGeneration() {
        synchronized (lock) {
            return currentGeneration;
        }
    }

    public void beginDisable() {
        synchronized (lock) {
            this.state = LifecycleState.DISABLING;
            this.currentGeneration++;
        }
    }

    public void markDisabled() {
        synchronized (lock) {
            this.state = LifecycleState.DISABLED;
        }
    }

    public AdmissionResult tryAdmit(boolean autocomplete, long routeGeneration) {
        synchronized (lock) {
            if (state != LifecycleState.ENABLED || routeGeneration != currentGeneration) {
                return AdmissionResult.rejected(RejectionReason.UNAVAILABLE);
            }
            if (autocomplete) {
                if (autocompleteInFlight >= maxConcurrentAutocomplete) {
                    return AdmissionResult.rejected(RejectionReason.BUSY);
                }
                autocompleteInFlight++;
            } else {
                if (slashInFlight >= maxConcurrentSlash) {
                    return AdmissionResult.rejected(RejectionReason.BUSY);
                }
                slashInFlight++;
            }
            return AdmissionResult.admitted(new AdmissionPermit(this, autocomplete));
        }
    }

    private void releaseSlot(boolean autocomplete) {
        synchronized (lock) {
            if (autocomplete) {
                if (autocompleteInFlight > 0) {
                    autocompleteInFlight--;
                }
            } else if (slashInFlight > 0) {
                slashInFlight--;
            }
            if (slashInFlight == 0 && autocompleteInFlight == 0) {
                lock.notifyAll();
            }
        }
    }

    public boolean awaitDrain(long timeoutNanos) throws InterruptedException {
        if (timeoutNanos <= 0L) {
            synchronized (lock) {
                return slashInFlight == 0 && autocompleteInFlight == 0;
            }
        }
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        synchronized (lock) {
            while (slashInFlight > 0 || autocompleteInFlight > 0) {
                long remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0L) {
                    return false;
                }
                long millis = TimeUnit.NANOSECONDS.toMillis(remaining);
                int nanos = (int) (remaining - TimeUnit.MILLISECONDS.toNanos(millis));
                lock.wait(millis, nanos);
            }
            return true;
        }
    }

    public int getSlashInFlight() {
        synchronized (lock) {
            return slashInFlight;
        }
    }

    public int getAutocompleteInFlight() {
        synchronized (lock) {
            return autocompleteInFlight;
        }
    }

    public LifecycleState getState() {
        synchronized (lock) {
            return state;
        }
    }
}
