package com.minebridge.core.command.sync;

import java.util.Objects;
import java.util.Optional;

/**
 * Result of a single Discord per-scope bulk-overwrite synchronization attempt.
 */
public record SyncOutcome(
        Status status,
        Optional<String> offendingCommandName,
        String diagnosticMessage,
        long retryAfterMillis) {

    public enum Status {
        SUCCESS,
        TRANSIENT_FAILURE,
        RATE_LIMITED,
        INVALID_PAYLOAD,
        ACCESS_DENIED,
        UNKNOWN_GUILD,
        CORE_ERROR
    }

    public SyncOutcome {
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(offendingCommandName, "offendingCommandName must not be null");
        Objects.requireNonNull(diagnosticMessage, "diagnosticMessage must not be null");
        if (retryAfterMillis < 0L) {
            throw new IllegalArgumentException("retryAfterMillis must not be negative");
        }
    }

    public static SyncOutcome success() {
        return new SyncOutcome(Status.SUCCESS, Optional.empty(), "OK", 0L);
    }

    public static SyncOutcome transientFailure(String message) {
        return new SyncOutcome(Status.TRANSIENT_FAILURE, Optional.empty(), message, 0L);
    }

    public static SyncOutcome rateLimited(String message, long retryAfterMillis) {
        return new SyncOutcome(Status.RATE_LIMITED, Optional.empty(), message, Math.max(0L, retryAfterMillis));
    }

    public static SyncOutcome invalidPayload(Optional<String> offendingCommandName, String message) {
        return new SyncOutcome(Status.INVALID_PAYLOAD, offendingCommandName, message, 0L);
    }

    public static SyncOutcome accessDenied(String message) {
        return new SyncOutcome(Status.ACCESS_DENIED, Optional.empty(), message, 0L);
    }

    public static SyncOutcome unknownGuild(String message) {
        return new SyncOutcome(Status.UNKNOWN_GUILD, Optional.empty(), message, 0L);
    }

    public static SyncOutcome coreError(String message) {
        return new SyncOutcome(Status.CORE_ERROR, Optional.empty(), message, 0L);
    }
}
