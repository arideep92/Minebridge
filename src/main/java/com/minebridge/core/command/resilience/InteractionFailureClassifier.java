package com.minebridge.core.command.resilience;

import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.core.command.dispatch.InteractionTransport;

import java.util.Objects;

/**
 * Single, shared classification of interaction and dispatch failures for Core diagnostics.
 *
 * <p>Distinguishes expected user mistakes, permission and security rejections, expired
 * interactions, temporary infrastructure failures, configuration problems, extension failures
 * and unexpected internal errors, so logging can choose the appropriate level and message
 * instead of reporting everything as a uniform "handler failure".
 *
 * <p>Handler exceptions are never classified as expired interactions: only a Discord
 * {@code 10062}, an API-reported expiry, or a locally elapsed deadline/token is an expiry.
 */
public final class InteractionFailureClassifier {

    /** Severity used by Core when reporting a classified failure. */
    public enum Severity {
        /** An expected, benign outcome that does not need a stack trace. */
        EXPECTED,
        /** A user-facing rejection or timeout worth one clear warning. */
        WARNING,
        /** An unexpected internal failure that must retain its stack trace. */
        INTERNAL
    }

    /**
     * Diagnostic category for structured log messages.
     */
    public enum Category {
        /** The interaction is expired or unknown at Discord. */
        INTERACTION_EXPIRED,
        /** Discord throttled the request; retryable but never retried automatically. */
        RATE_LIMITED,
        /** Discord rejected the request due to permissions or access. */
        PERMISSION_OR_ACCESS,
        /** Discord rejected the request for an API reason (400, 10008, ...). */
        DISCORD_API_ERROR,
        /** Network or transport failure; Discord's state cannot be determined. */
        TRANSPORT_OR_NETWORK,
        /** Core failed before or during dispatch, unrelated to Discord's response. */
        CORE_INTERNAL_ERROR,
        /** A handler exceeded its configured timeout. */
        HANDLER_TIMEOUT,
        /** A handler threw; could be an extension bug or a deliberate user-facing error. */
        HANDLER_EXCEPTION
    }

    private InteractionFailureClassifier() {
    }

    /**
     * Classifies a {@link Throwable} observed at an interaction boundary.
     *
     * @param error the failure; must not be {@code null}
     * @return the diagnostic category; never {@code null}
     */
    public static Category categoryOf(Throwable error) {
        Objects.requireNonNull(error, "error must not be null");

        InteractionDeliveryException delivery = unwrapDelivery(error);
        if (delivery != null) {
            return categoryOf(delivery.getReason());
        }
        return Category.HANDLER_EXCEPTION;
    }

    private static Category categoryOf(InteractionFailureReason reason) {
        return switch (reason) {
            case INTERACTION_EXPIRED -> Category.INTERACTION_EXPIRED;
            case RATE_LIMITED -> Category.RATE_LIMITED;
            case PERMISSION_OR_ACCESS_FAILURE -> Category.PERMISSION_OR_ACCESS;
            case DISCORD_API_ERROR -> Category.DISCORD_API_ERROR;
            case NETWORK_OR_TRANSPORT_FAILURE, AMBIGUOUS_TRANSPORT_FAILURE ->
                Category.TRANSPORT_OR_NETWORK;
            case CORE_INTERNAL_ERROR -> Category.CORE_INTERNAL_ERROR;
        };
    }

    /**
     * Classifies a {@link InteractionTransport.TransportResult} status.
     *
     * @param status the transport status; must not be {@code null}
     * @return the diagnostic category; never {@code null}
     */
    public static Category categoryOf(
            InteractionTransport.TransportResult.Status status) {
        Objects.requireNonNull(status, "status must not be null");
        return switch (status) {
            case SUCCESS -> Category.HANDLER_TIMEOUT;
            case UNKNOWN_MESSAGE_10008 -> Category.DISCORD_API_ERROR;
            case UNKNOWN_INTERACTION_10062 -> Category.INTERACTION_EXPIRED;
            case DEFINITIVE_4XX -> Category.DISCORD_API_ERROR;
            case AMBIGUOUS_FAILURE -> Category.TRANSPORT_OR_NETWORK;
            case RATE_LIMITED -> Category.RATE_LIMITED;
            case PERMISSION_DENIED -> Category.PERMISSION_OR_ACCESS;
            case NETWORK_FAILURE -> Category.TRANSPORT_OR_NETWORK;
        };
    }

    /**
     * Chooses the reporting severity for a category.
     *
     * <p>Everything except {@link Category#HANDLER_TIMEOUT} and benign Discord outcomes keeps
     * {@link Severity#INTERNAL} for unexpected handler exceptions so their stack traces are
     * retained.
     *
     * @param category the diagnostic category; must not be {@code null}
     * @return the reporting severity; never {@code null}
     */
    public static Severity severityOf(Category category) {
        Objects.requireNonNull(category, "category must not be null");
        return switch (category) {
            case INTERACTION_EXPIRED, RATE_LIMITED, HANDLER_TIMEOUT -> Severity.WARNING;
            case PERMISSION_OR_ACCESS, DISCORD_API_ERROR, TRANSPORT_OR_NETWORK,
                 CORE_INTERNAL_ERROR, HANDLER_EXCEPTION -> Severity.INTERNAL;
        };
    }

    /**
     * Returns {@code true} when the failure should retain its full stack trace in Core logs.
     *
     * <p>Expected-and-benign outcomes such as an expired interaction do not need a stack
     * trace. Everything that is genuinely unexpected does.
     */
    public static boolean retainsStackTrace(Category category) {
        return severityOf(category) == Severity.INTERNAL;
    }

    /**
     * Maps a delivery failure reason to its diagnostic category.
     *
     * @param reason the failure reason; must not be {@code null}
     * @return the diagnostic category; never {@code null}
     */
    public static Category categoryOfReason(InteractionFailureReason reason) {
        Objects.requireNonNull(reason, "reason must not be null");
        return switch (reason) {
            case INTERACTION_EXPIRED -> Category.INTERACTION_EXPIRED;
            case RATE_LIMITED -> Category.RATE_LIMITED;
            case PERMISSION_OR_ACCESS_FAILURE -> Category.PERMISSION_OR_ACCESS;
            case DISCORD_API_ERROR -> Category.DISCORD_API_ERROR;
            case NETWORK_OR_TRANSPORT_FAILURE, AMBIGUOUS_TRANSPORT_FAILURE ->
                Category.TRANSPORT_OR_NETWORK;
            case CORE_INTERNAL_ERROR -> Category.CORE_INTERNAL_ERROR;
        };
    }

    private static InteractionDeliveryException unwrapDelivery(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof InteractionDeliveryException delivery) {
                return delivery;
            }
            if (current instanceof java.util.concurrent.CompletionException
                    || current instanceof java.util.concurrent.ExecutionException) {
                current = current.getCause();
            } else {
                return null;
            }
        }
        return null;
    }
}