package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;

import java.util.Objects;

/**
 * Deadline-driven safety net that guarantees a Discord interaction is acknowledged inside
 * Discord's ~3-second initial-response window even when an extension handler is slow, or
 * when Core's executor admission is delayed.
 *
 * <h2>Why this exists</h2>
 * Discord invalidates the interaction token when the initial response is not sent within
 * roughly three seconds, after which every subsequent request fails with
 * {@code 10062 Unknown Interaction}. Because the initial acknowledgement is otherwise
 * performed only by an extension handler, a handler that does validation, database, or
 * network work before acknowledging can lose the interaction irretrievably.
 *
 * <h2>How it works</h2>
 * A one-shot task is scheduled for {@link #SLASH_ACK_SAFETY_MARGIN_NANOS} before the deadline.
 * When it fires, it calls {@link InteractionResponder#deferReply(ResponseVisibility)} on the
 * interaction's own responder. That call is atomic and state-machine guarded, so:
 * <ul>
 *   <li>If the handler has already acknowledged, the safety defer fails with
 *       {@link IllegalStateException} and Core takes no action; the interaction is unharmed.</li>
 *   <li>If the handler has not acknowledged yet, the safety defer <em>becomes</em> the
 *       initial acknowledgement, so the interaction survives and the handler then delivers
 *       its result via {@link InteractionResponder#editOriginal(CommandReply)} exactly as it
 *       would after its own {@code deferReply}.</li>
 * </ul>
 * There is therefore never a second initial acknowledgement, and never a lost interaction.
 *
 * <h2>Interaction with extension contracts</h2>
 * Handlers must already tolerate an initial acknowledgement they did not perform: the
 * {@link InteractionResponder} contract documents that concurrent initial-acknowledgement
 * attempts fail with {@link IllegalStateException}. That path is normally unreachable for a
 * handler; this safety net is the reason it must be handled. Handlers that catch
 * {@link IllegalStateException} and fall back to {@code editOriginal} require no change and
 * gain resilience for free.
 */
public final class AckAssurance {

    /**
     * Outcome of a safety-defer attempt, so the caller can report it through its own
     * observability boundary rather than Core logging from a queue thread.
     */
    public enum Outcome {
        /** Core performed the acknowledgement on the interaction's behalf. */
        ACKNOWLEDGED_BY_CORE,
        /** The handler had already acknowledged, so Core took no action. */
        ALREADY_ACKNOWLEDGED,
        /** The deadline had elapsed, so the interaction was already lost. */
        DEADLINE_ELAPSED,
        /** The handler raced Core and won, so Core took no action. */
        RACE_LOST,
        /** The safety defer itself failed (e.g. expired token). */
        FAILED
    }

    /**
     * Callback informed of each safety-defer outcome.
     */
    @FunctionalInterface
    public interface OutcomeListener {
        void onOutcome(AckAssurance.Outcome outcome, String operationLabel, String extensionId);
    }

    public static final OutcomeListener SILENT_OUTCOME_LISTENER = (outcome, operation, extensionId) -> {};

    /**
     * How long before the Discord deadline Core fires its safety defer. Discord's real window
     * is 3 seconds; {@link InteractionDispatcher#SLASH_ACK_DEADLINE_NANOS} already models that,
     * and this margin reserves the remaining time for the HTTP round trip.
     */
    public static final long SLASH_ACK_SAFETY_MARGIN_NANOS = 750_000_000L;

    private final OutcomeListener outcomeListener;

    public AckAssurance() {
        this(SILENT_OUTCOME_LISTENER);
    }

    public AckAssurance(OutcomeListener outcomeListener) {
        this.outcomeListener = outcomeListener != null ? outcomeListener : SILENT_OUTCOME_LISTENER;
    }

    /**
     * Attempts a safety-net deferral for an interaction whose handler has not acknowledged
     * in time. Never throws; never performs a second acknowledgement.
     *
     * @param responder      the interaction's responder; must not be {@code null}
     * @param operationLabel short, secret-free label for diagnostics (e.g. {@code /link})
     * @param extensionId    the owning extension id for diagnostics; may be {@code null}
     * @return the {@link Outcome}; never {@code null}
     */
    public Outcome trySafetyDefer(
            InteractionResponder responder, String operationLabel, String extensionId) {
        Objects.requireNonNull(responder, "responder must not be null");

        if (responder.getAcknowledgementState() != AcknowledgementState.PENDING) {
            // The handler (or a previous safety attempt) already claimed the acknowledgement.
            return report(Outcome.ALREADY_ACKNOWLEDGED, operationLabel, extensionId);
        }
        if (responder.getAckDeadlineState() != AckDeadlineState.WITHIN_DEADLINE) {
            // Too late to help: the token is already invalid at Discord.
            return report(Outcome.DEADLINE_ELAPSED, operationLabel, extensionId);
        }

        try {
            responder.deferReply(ResponseVisibility.EPHEMERAL);
        } catch (IllegalStateException alreadyAcknowledged) {
            // Lost the race against the handler's own acknowledgement. That outcome is
            // correct and requires no recovery: the handler continues normally.
            return report(Outcome.RACE_LOST, operationLabel, extensionId);
        } catch (RuntimeException failure) {
            return report(Outcome.FAILED, operationLabel, extensionId);
        }

        return report(Outcome.ACKNOWLEDGED_BY_CORE, operationLabel, extensionId);
    }

    private Outcome report(
            Outcome outcome, String operationLabel, String extensionId) {
        try {
            outcomeListener.onOutcome(outcome, operationLabel, extensionId);
        } catch (RuntimeException ignored) {
            // Observer failures must never destabilise dispatch.
        }
        return outcome;
    }
}