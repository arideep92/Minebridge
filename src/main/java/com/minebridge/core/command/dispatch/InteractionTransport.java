package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.component.ModalDefinition;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Non-blocking transport boundary for Discord interaction acknowledgements, edits,
 * deletions, follow-ups, and autocomplete responses.
 */
public interface InteractionTransport {

    record TransportResult(
            Status status,
            InteractionFailureReason failureReason,
            String message,
            Throwable cause) {

        public enum Status {
            SUCCESS,
            UNKNOWN_MESSAGE_10008,
            UNKNOWN_INTERACTION_10062,
            DEFINITIVE_4XX,
            AMBIGUOUS_FAILURE,
            RATE_LIMITED,
            PERMISSION_DENIED,
            NETWORK_FAILURE
        }

        public static TransportResult success() {
            return new TransportResult(Status.SUCCESS, null, "OK", null);
        }

        public static TransportResult unknownMessage(String message, Throwable cause) {
            return new TransportResult(
                    Status.UNKNOWN_MESSAGE_10008, InteractionFailureReason.DISCORD_API_ERROR, message, cause);
        }

        public static TransportResult unknownInteraction(String message, Throwable cause) {
            return new TransportResult(
                    Status.UNKNOWN_INTERACTION_10062, InteractionFailureReason.INTERACTION_EXPIRED, message, cause);
        }

        public static TransportResult definitiveError(String message, Throwable cause) {
            return new TransportResult(
                    Status.DEFINITIVE_4XX, InteractionFailureReason.DISCORD_API_ERROR, message, cause);
        }

        public static TransportResult rateLimited(String message, Throwable cause) {
            return new TransportResult(
                    Status.RATE_LIMITED, InteractionFailureReason.RATE_LIMITED, message, cause);
        }

        public static TransportResult permissionDenied(String message, Throwable cause) {
            return new TransportResult(
                    Status.PERMISSION_DENIED, InteractionFailureReason.PERMISSION_OR_ACCESS_FAILURE, message, cause);
        }

        public static TransportResult networkFailure(String message, Throwable cause) {
            return new TransportResult(
                    Status.NETWORK_FAILURE, InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE, message, cause);
        }

        public static TransportResult ambiguousFailure(String message, Throwable cause) {
            return new TransportResult(
                    Status.AMBIGUOUS_FAILURE, InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE, message, cause);
        }
    }

    CompletableFuture<TransportResult> sendInitialReply(CommandReply reply, ResponseVisibility visibility);

    CompletableFuture<TransportResult> sendDeferReply(ResponseVisibility visibility);

    CompletableFuture<TransportResult> sendEditOriginal(CommandReply reply);

    CompletableFuture<TransportResult> sendDeleteOriginal();

    CompletableFuture<TransportResult> sendFollowup(CommandReply reply, ResponseVisibility visibility);

    CompletableFuture<TransportResult> sendAutocompleteChoices(List<CommandChoice> choices);

    default void bindExtensionId(String extensionId) {
    }

    default CompletableFuture<TransportResult> sendDeferEdit() {
        return CompletableFuture.completedFuture(
                TransportResult.definitiveError("Defer edit not supported by transport", null));
    }

    default CompletableFuture<TransportResult> sendShowModal(ModalDefinition modal) {
        return CompletableFuture.completedFuture(
                TransportResult.definitiveError("Show modal not supported by transport", null));
    }
}
