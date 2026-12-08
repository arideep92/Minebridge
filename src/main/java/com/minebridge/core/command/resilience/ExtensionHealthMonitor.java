package com.minebridge.core.command.resilience;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Tracks per-extension operational health without automatically disabling extensions
 * on handler failures or timeouts.
 */
public final class ExtensionHealthMonitor {

    public static final int DEFAULT_FAILURE_THRESHOLD = 5;
    public static final int DEFAULT_RECOVERY_SUCCESS_THRESHOLD = 3;

    public enum ExtensionHealthState {
        HEALTHY,
        DEGRADED,
        FAILED,
        DISABLED
    }

    private static final class HealthRecord {
        private final Object lock = new Object();
        private ExtensionHealthState state = ExtensionHealthState.HEALTHY;
        private int consecutiveFailures;
        private int consecutiveSuccesses;
    }

    private final int failureThreshold;
    private final int recoverySuccessThreshold;
    private final Consumer<String> warnLogger;
    private final Map<String, HealthRecord> records = new ConcurrentHashMap<>();

    public ExtensionHealthMonitor(Consumer<String> warnLogger) {
        this(DEFAULT_FAILURE_THRESHOLD, DEFAULT_RECOVERY_SUCCESS_THRESHOLD, warnLogger);
    }

    public ExtensionHealthMonitor(
            int failureThreshold,
            int recoverySuccessThreshold,
            Consumer<String> warnLogger) {
        if (failureThreshold <= 0 || recoverySuccessThreshold <= 0) {
            throw new IllegalArgumentException("Thresholds must be positive");
        }
        this.failureThreshold = failureThreshold;
        this.recoverySuccessThreshold = recoverySuccessThreshold;
        this.warnLogger = Objects.requireNonNull(warnLogger, "warnLogger must not be null");
    }

    public void recordEnableSuccess(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        synchronized (record.lock) {
            record.state = ExtensionHealthState.HEALTHY;
            record.consecutiveFailures = 0;
            record.consecutiveSuccesses = 0;
        }
    }

    public void recordEnableFailure(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        synchronized (record.lock) {
            record.state = ExtensionHealthState.FAILED;
        }
    }

    public void recordReloadSuccess(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        synchronized (record.lock) {
            record.state = ExtensionHealthState.HEALTHY;
            record.consecutiveFailures = 0;
            record.consecutiveSuccesses = 0;
        }
    }

    public void recordReloadFailureWithRollback(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        synchronized (record.lock) {
            if (record.state == ExtensionHealthState.HEALTHY) {
                record.state = ExtensionHealthState.DEGRADED;
            }
            record.consecutiveSuccesses = 0;
        }
    }

    public void recordDisable(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        synchronized (record.lock) {
            record.state = ExtensionHealthState.DISABLED;
            record.consecutiveFailures = 0;
            record.consecutiveSuccesses = 0;
        }
    }

    public void recordHandlerFailure(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        boolean becameDegraded = false;
        synchronized (record.lock) {
            if (record.state == ExtensionHealthState.FAILED
                    || record.state == ExtensionHealthState.DISABLED) {
                return;
            }
            record.consecutiveSuccesses = 0;
            record.consecutiveFailures++;
            if (record.state == ExtensionHealthState.HEALTHY
                    && record.consecutiveFailures >= failureThreshold) {
                record.state = ExtensionHealthState.DEGRADED;
                becameDegraded = true;
            }
        }
        if (becameDegraded) {
            warnLogger.accept("Extension '" + extensionId + "' transitioned to DEGRADED after "
                    + failureThreshold + " consecutive handler failures/timeouts");
        }
    }

    public void recordHandlerSuccess(String extensionId) {
        HealthRecord record = records.computeIfAbsent(extensionId, ignored -> new HealthRecord());
        synchronized (record.lock) {
            if (record.state == ExtensionHealthState.FAILED
                    || record.state == ExtensionHealthState.DISABLED) {
                return;
            }
            record.consecutiveFailures = 0;
            if (record.state == ExtensionHealthState.DEGRADED) {
                record.consecutiveSuccesses++;
                if (record.consecutiveSuccesses >= recoverySuccessThreshold) {
                    record.state = ExtensionHealthState.HEALTHY;
                    record.consecutiveSuccesses = 0;
                }
            }
        }
    }

    public ExtensionHealthState getHealthState(String extensionId) {
        HealthRecord record = records.get(extensionId);
        if (record == null) {
            return ExtensionHealthState.DISABLED;
        }
        synchronized (record.lock) {
            return record.state;
        }
    }
}
