package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.AutocompleteResponder;
import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.LongSupplier;

/**
 * Core implementation of {@link AutocompleteResponder} using the shared
 * {@link AcknowledgementState} restricted to {@code PENDING}, {@code INITIAL_ACK_IN_FLIGHT},
 * {@code REPLIED}, and {@code UNCERTAIN}.
 */
public final class CoreAutocompleteResponder implements AutocompleteResponder {

    public static final int MAX_AUTOCOMPLETE_CHOICES = 25;

    private final InteractionTransport transport;
    private final CommandOptionType expectedOptionType;
    private final long ackDeadlineNanos;
    private final LongSupplier nanoTimeSource;
    private final Object lock = new Object();

    private AcknowledgementState state = AcknowledgementState.PENDING;

    public CoreAutocompleteResponder(
            InteractionTransport transport,
            CommandOptionType expectedOptionType,
            long ackDeadlineNanos,
            LongSupplier nanoTimeSource) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.expectedOptionType = Objects.requireNonNull(expectedOptionType, "expectedOptionType must not be null");
        this.ackDeadlineNanos = ackDeadlineNanos;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
    }

    @Override
    public AcknowledgementState getAcknowledgementState() {
        synchronized (lock) {
            return state;
        }
    }

    @Override
    public AckDeadlineState getAckDeadlineState() {
        return (nanoTimeSource.getAsLong() - ackDeadlineNanos >= 0L)
                ? AckDeadlineState.DEADLINE_ELAPSED
                : AckDeadlineState.WITHIN_DEADLINE;
    }

    @Override
    public CompletionStage<Void> respond(List<CommandChoice> choices) {
        Objects.requireNonNull(choices, "choices must not be null");
        if (choices.size() > MAX_AUTOCOMPLETE_CHOICES) {
            throw new IllegalArgumentException(
                    "Autocomplete response cannot exceed " + MAX_AUTOCOMPLETE_CHOICES + " choices");
        }
        List<CommandChoice> copy = List.copyOf(choices);
        for (CommandChoice choice : copy) {
            if (choice.optionType() != expectedOptionType) {
                throw new IllegalArgumentException(
                        "Choice type " + choice.optionType() + " does not match focused option type "
                                + expectedOptionType);
            }
        }

        synchronized (lock) {
            if (state != AcknowledgementState.PENDING) {
                throw new IllegalStateException(
                        "Autocomplete interaction already acknowledged (state: " + state + ")");
            }
            if (nanoTimeSource.getAsLong() - ackDeadlineNanos >= 0L) {
                throw new IllegalStateException("Autocomplete acknowledgement deadline has elapsed");
            }
            state = AcknowledgementState.INITIAL_ACK_IN_FLIGHT;
        }

        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture<InteractionTransport.TransportResult> transportFuture;
        try {
            transportFuture = transport.sendAutocompleteChoices(copy);
        } catch (Throwable t) {
            synchronized (lock) {
                state = AcknowledgementState.PENDING;
            }
            result.completeExceptionally(new InteractionDeliveryException(
                    InteractionFailureReason.CORE_INTERNAL_ERROR,
                    "Failed before HTTP dispatch: " + t.getMessage(),
                    t));
            return result;
        }

        transportFuture.whenComplete((tr, error) -> {
            InteractionTransport.TransportResult resolved = tr != null
                    ? tr
                    : InteractionTransport.TransportResult.ambiguousFailure(
                    error != null ? error.getMessage() : "unknown error", error);

            synchronized (lock) {
                if (resolved.status() == InteractionTransport.TransportResult.Status.SUCCESS) {
                    state = AcknowledgementState.REPLIED;
                    result.complete(null);
                } else if (resolved.status() == InteractionTransport.TransportResult.Status.DEFINITIVE_4XX) {
                    state = AcknowledgementState.PENDING;
                    result.completeExceptionally(new InteractionDeliveryException(
                            InteractionFailureReason.DISCORD_API_ERROR,
                            resolved.message(),
                            resolved.cause()));
                } else if (resolved.status() == InteractionTransport.TransportResult.Status.UNKNOWN_INTERACTION_10062) {
                    state = AcknowledgementState.PENDING;
                    result.completeExceptionally(new InteractionDeliveryException(
                            InteractionFailureReason.INTERACTION_EXPIRED,
                            resolved.message(),
                            resolved.cause()));
                } else {
                    state = AcknowledgementState.UNCERTAIN;
                    result.completeExceptionally(new InteractionDeliveryException(
                            InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE,
                            resolved.message(),
                            resolved.cause()));
                }
            }
        });
        return result;
    }
}
