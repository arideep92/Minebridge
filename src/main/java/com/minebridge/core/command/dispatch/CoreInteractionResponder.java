package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.TokenState;
import com.minebridge.api.component.ComponentResponder;
import com.minebridge.api.component.ModalDefinition;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Core implementation of {@link InteractionResponder} enforcing Phase 3B.2's atomic initial
 * acknowledgement, projected-state validation, FIFO post-ACK queue, {@code 10008} reconciliation,
 * and monotonic deadline/token tracking.
 */
public final class CoreInteractionResponder implements ComponentResponder {

    public static final long INITIAL_ACK_DEADLINE_NANOS = 3_000_000_000L;
    public static final long TOKEN_LIFETIME_NANOS = 15L * 60L * 1_000_000_000L;

    private enum OpType {
        EDIT,
        DELETE,
        FOLLOWUP
    }

    private record QueuedOp(
            OpType type,
            Supplier<CompletableFuture<InteractionTransport.TransportResult>> action,
            CompletableFuture<Void> future) {
    }

    private final InteractionTransport transport;
    private final long receivedNanos;
    private final long ackDeadlineNanos;
    private final LongSupplier nanoTimeSource;
    private final Object lock = new Object();
    private final Queue<QueuedOp> postAckQueue = new ArrayDeque<>();

    private AcknowledgementState actualState = AcknowledgementState.PENDING;
    private AcknowledgementState projectedState = AcknowledgementState.PENDING;
    private TokenState tokenState = TokenState.BEFORE_ACK;
    private long tokenActivatedNanos;
    private boolean postAckInFlight;
    private volatile Consumer<InteractionFailureReason> deliveryFailureObserver;

    public CoreInteractionResponder(
            InteractionTransport transport,
            long receivedNanos,
            LongSupplier nanoTimeSource) {
        this(transport, receivedNanos, receivedNanos + INITIAL_ACK_DEADLINE_NANOS, nanoTimeSource);
    }

    public CoreInteractionResponder(
            InteractionTransport transport,
            long receivedNanos,
            long ackDeadlineNanos,
            LongSupplier nanoTimeSource) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
        this.receivedNanos = receivedNanos;
        this.ackDeadlineNanos = ackDeadlineNanos;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
    }

    public void bindExtensionId(String extensionId) {
        transport.bindExtensionId(extensionId);
    }

    public void setDeliveryFailureObserver(Consumer<InteractionFailureReason> deliveryFailureObserver) {
        this.deliveryFailureObserver = deliveryFailureObserver;
    }

    private void notifyDeliveryFailure(InteractionFailureReason reason) {
        Consumer<InteractionFailureReason> observer = this.deliveryFailureObserver;
        if (observer != null && reason != null) {
            try {
                observer.accept(reason);
            } catch (RuntimeException ignored) {
                // Metrics/diagnostic observer failures must never corrupt responder state or queue draining
            }
        }
    }

    @Override
    public AcknowledgementState getAcknowledgementState() {
        synchronized (lock) {
            return actualState;
        }
    }

    @Override
    public AckDeadlineState getAckDeadlineState() {
        long now = nanoTimeSource.getAsLong();
        return (now - ackDeadlineNanos >= 0L)
                ? AckDeadlineState.DEADLINE_ELAPSED
                : AckDeadlineState.WITHIN_DEADLINE;
    }

    @Override
    public TokenState getTokenState() {
        synchronized (lock) {
            return computeTokenStateLocked(nanoTimeSource.getAsLong());
        }
    }

    private TokenState computeTokenStateLocked(long nowNanos) {
        if (tokenState == TokenState.ACTIVE
                && (nowNanos - tokenActivatedNanos >= TOKEN_LIFETIME_NANOS)) {
            tokenState = TokenState.LOCALLY_EXPIRED;
        }
        return tokenState;
    }

    @Override
    public CompletionStage<Void> reply(CommandReply reply, ResponseVisibility visibility) {
        Objects.requireNonNull(reply, "reply must not be null");
        Objects.requireNonNull(visibility, "visibility must not be null");
        return beginInitialAck(
                () -> transport.sendInitialReply(reply, visibility),
                AcknowledgementState.REPLIED);
    }

    @Override
    public CompletionStage<Void> deferReply(ResponseVisibility visibility) {
        Objects.requireNonNull(visibility, "visibility must not be null");
        AcknowledgementState target = visibility == ResponseVisibility.EPHEMERAL
                ? AcknowledgementState.DEFERRED_EPHEMERAL
                : AcknowledgementState.DEFERRED_PUBLIC;
        return beginInitialAck(() -> transport.sendDeferReply(visibility), target);
    }

    @Override
    public CompletionStage<Void> deferEdit() {
        return beginInitialAck(transport::sendDeferEdit, AcknowledgementState.DEFERRED_EDIT);
    }

    @Override
    public CompletionStage<Void> showModal(ModalDefinition modal) {
        Objects.requireNonNull(modal, "modal must not be null");
        return beginInitialAck(() -> transport.sendShowModal(modal), AcknowledgementState.MODAL_SHOWN);
    }

    private CompletionStage<Void> beginInitialAck(
            Supplier<CompletableFuture<InteractionTransport.TransportResult>> action,
            AcknowledgementState successState) {
        long now = nanoTimeSource.getAsLong();
        synchronized (lock) {
            TokenState currentToken = computeTokenStateLocked(now);
            if (currentToken == TokenState.DISCORD_EXPIRED || currentToken == TokenState.LOCALLY_EXPIRED) {
                throw new IllegalStateException("Interaction token has expired: " + currentToken);
            }
            if (actualState != AcknowledgementState.PENDING) {
                throw new IllegalStateException(
                        "Initial acknowledgement already attempted (state: " + actualState + ")");
            }
            if (now - ackDeadlineNanos >= 0L) {
                throw new IllegalStateException("Initial acknowledgement deadline has elapsed");
            }
            actualState = AcknowledgementState.INITIAL_ACK_IN_FLIGHT;
            projectedState = AcknowledgementState.INITIAL_ACK_IN_FLIGHT;
        }

        CompletableFuture<Void> result = new CompletableFuture<>();
        CompletableFuture<InteractionTransport.TransportResult> transportFuture;
        try {
            transportFuture = action.get();
        } catch (Throwable t) {
            synchronized (lock) {
                actualState = AcknowledgementState.PENDING;
                projectedState = AcknowledgementState.PENDING;
            }
            result.completeExceptionally(new InteractionDeliveryException(
                    InteractionFailureReason.CORE_INTERNAL_ERROR,
                    "Failed before HTTP dispatch: " + t.getMessage(),
                    t));
            notifyDeliveryFailure(InteractionFailureReason.CORE_INTERNAL_ERROR);
            return result;
        }

        transportFuture.whenComplete((tr, error) -> {
            InteractionTransport.TransportResult resolved = tr != null
                    ? tr
                    : InteractionTransport.TransportResult.ambiguousFailure(
                    error != null ? error.getMessage() : "unknown error", error);

            InteractionFailureReason failureReason = null;
            synchronized (lock) {
                if (resolved.status() == InteractionTransport.TransportResult.Status.SUCCESS) {
                    actualState = successState;
                    projectedState = successState;
                    tokenState = TokenState.ACTIVE;
                    tokenActivatedNanos = nanoTimeSource.getAsLong();
                    result.complete(null);
                    return;
                }
                if (resolved.status() == InteractionTransport.TransportResult.Status.UNKNOWN_INTERACTION_10062) {
                    // Discord 10062 is terminal: the interaction token is dead and no further
                    // request can ever be acknowledged. The state machine must NOT reopen to
                    // PENDING; doing so would let a caller attempt a forbidden second ACK.
                    // UNCERTAIN + DISCORD_EXPIRED is the API's modelled representation of a
                    // definitively-failed initial acknowledgement that must never be retried.
                    actualState = AcknowledgementState.UNCERTAIN;
                    projectedState = AcknowledgementState.UNCERTAIN;
                    tokenState = TokenState.DISCORD_EXPIRED;
                    failureReason = InteractionFailureReason.INTERACTION_EXPIRED;
                    result.completeExceptionally(new InteractionDeliveryException(
                            failureReason,
                            resolved.message(),
                            resolved.cause()));
                } else if (resolved.status() == InteractionTransport.TransportResult.Status.DEFINITIVE_4XX
                        || resolved.status() == InteractionTransport.TransportResult.Status.PERMISSION_DENIED
                        || resolved.status() == InteractionTransport.TransportResult.Status.RATE_LIMITED) {
                    // A definitive Discord rejection proves the initial response was NOT accepted.
                    // The handler can safely retry the initial ACK, so reopen to PENDING and carry
                    // the specific classification instead of collapsing everything to generic.
                    actualState = AcknowledgementState.PENDING;
                    projectedState = AcknowledgementState.PENDING;
                    failureReason = resolved.failureReason() != null
                            ? resolved.failureReason()
                            : InteractionFailureReason.DISCORD_API_ERROR;
                    result.completeExceptionally(new InteractionDeliveryException(
                            failureReason,
                            resolved.message(),
                            resolved.cause()));
                } else {
                    // Ambiguous transport/5xx failure -> UNCERTAIN + BEFORE_ACK
                    actualState = AcknowledgementState.UNCERTAIN;
                    projectedState = AcknowledgementState.UNCERTAIN;
                    failureReason = resolved.failureReason() != null
                            ? resolved.failureReason()
                            : InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE;
                    result.completeExceptionally(new InteractionDeliveryException(
                            failureReason,
                            resolved.message(),
                            resolved.cause()));
                }
            }
            notifyDeliveryFailure(failureReason);
        });
        return result;
    }

    @Override
    public CompletionStage<Void> editOriginal(CommandReply reply) {
        Objects.requireNonNull(reply, "reply must not be null");
        return enqueuePostAck(OpType.EDIT, () -> transport.sendEditOriginal(reply));
    }

    @Override
    public CompletionStage<Void> deleteOriginal() {
        return enqueuePostAck(OpType.DELETE, transport::sendDeleteOriginal);
    }

    @Override
    public CompletionStage<Void> sendFollowup(CommandReply reply, ResponseVisibility visibility) {
        Objects.requireNonNull(reply, "reply must not be null");
        Objects.requireNonNull(visibility, "visibility must not be null");
        return enqueuePostAck(OpType.FOLLOWUP, () -> transport.sendFollowup(reply, visibility));
    }

    private CompletionStage<Void> enqueuePostAck(
            OpType opType,
            Supplier<CompletableFuture<InteractionTransport.TransportResult>> action) {
        long now = nanoTimeSource.getAsLong();
        CompletableFuture<Void> future = new CompletableFuture<>();
        boolean dispatchNow = false;

        synchronized (lock) {
            TokenState currentToken = computeTokenStateLocked(now);
            validatePostAckPreconditions(opType, projectedState, currentToken, now);

            projectedState = projectState(opType, projectedState);
            postAckQueue.add(new QueuedOp(opType, action, future));
            if (!postAckInFlight) {
                postAckInFlight = true;
                dispatchNow = true;
            }
        }

        if (dispatchNow) {
            drainPostAckQueue();
        }
        return future;
    }

    private void drainPostAckQueue() {
        while (true) {
            QueuedOp next;
            long now = nanoTimeSource.getAsLong();
            synchronized (lock) {
                next = postAckQueue.poll();
                if (next == null) {
                    postAckInFlight = false;
                    return;
                }
                TokenState currentToken = computeTokenStateLocked(now);
                try {
                    validatePostAckPreconditions(next.type(), actualState, currentToken, now);
                } catch (IllegalStateException ex) {
                    recomputeProjectedLocked();
                    next.future().completeExceptionally(ex);
                    continue;
                }
            }

            CompletableFuture<InteractionTransport.TransportResult> transportFuture;
            try {
                transportFuture = next.action().get();
            } catch (Throwable t) {
                synchronized (lock) {
                    recomputeProjectedLocked();
                }
                next.future().completeExceptionally(new InteractionDeliveryException(
                        InteractionFailureReason.CORE_INTERNAL_ERROR,
                        "Failed before HTTP dispatch: " + t.getMessage(),
                        t));
                notifyDeliveryFailure(InteractionFailureReason.CORE_INTERNAL_ERROR);
                continue;
            }

            transportFuture.whenComplete((tr, error) -> {
                InteractionTransport.TransportResult resolved = tr != null
                        ? tr
                        : InteractionTransport.TransportResult.ambiguousFailure(
                        error != null ? error.getMessage() : "unknown error", error);

                InteractionFailureReason failureReason;
                synchronized (lock) {
                    failureReason = applyPostAckOutcomeLocked(next, resolved);
                }
                notifyDeliveryFailure(failureReason);
                drainPostAckQueue();
            });
            return;
        }
    }

    private InteractionFailureReason applyPostAckOutcomeLocked(
            QueuedOp op, InteractionTransport.TransportResult resolved) {
        if (resolved.status() == InteractionTransport.TransportResult.Status.SUCCESS) {
            if (actualState == AcknowledgementState.UNCERTAIN) {
                tokenState = TokenState.ACTIVE;
                tokenActivatedNanos = nanoTimeSource.getAsLong();
            }
            actualState = op.type() == OpType.DELETE
                    ? AcknowledgementState.DELETED
                    : (op.type() == OpType.EDIT ? AcknowledgementState.REPLIED : actualState);
            recomputeProjectedLocked();
            op.future().complete(null);
            return null;
        }

        if (resolved.status() == InteractionTransport.TransportResult.Status.UNKNOWN_INTERACTION_10062) {
            tokenState = TokenState.DISCORD_EXPIRED;
            recomputeProjectedLocked();
            op.future().completeExceptionally(new InteractionDeliveryException(
                    InteractionFailureReason.INTERACTION_EXPIRED,
                    resolved.message(),
                    resolved.cause()));
            return InteractionFailureReason.INTERACTION_EXPIRED;
        }

        if (resolved.status() == InteractionTransport.TransportResult.Status.UNKNOWN_MESSAGE_10008) {
            if (actualState == AcknowledgementState.DEFERRED_PUBLIC
                    || actualState == AcknowledgementState.DEFERRED_EPHEMERAL
                    || actualState == AcknowledgementState.DEFERRED_EDIT
                    || actualState == AcknowledgementState.REPLIED) {
                actualState = AcknowledgementState.DELETED;
            }
            // From UNCERTAIN + BEFORE_ACK, remain UNCERTAIN + BEFORE_ACK.
            recomputeProjectedLocked();
            op.future().completeExceptionally(new InteractionDeliveryException(
                    InteractionFailureReason.DISCORD_API_ERROR,
                    resolved.message(),
                    resolved.cause()));
            return InteractionFailureReason.DISCORD_API_ERROR;
        }

        recomputeProjectedLocked();
        InteractionFailureReason reason = resolved.failureReason() != null
                ? resolved.failureReason()
                : InteractionFailureReason.DISCORD_API_ERROR;
        op.future().completeExceptionally(new InteractionDeliveryException(
                reason, resolved.message(), resolved.cause()));
        return reason;
    }

    private void recomputeProjectedLocked() {
        AcknowledgementState proj = actualState;
        for (QueuedOp remaining : postAckQueue) {
            if (isValidForState(remaining.type(), proj)) {
                proj = projectState(remaining.type(), proj);
            }
        }
        projectedState = proj;
    }

    private void validatePostAckPreconditions(
            OpType opType,
            AcknowledgementState state,
            TokenState currentToken,
            long nowNanos) {
        if (currentToken == TokenState.DISCORD_EXPIRED || currentToken == TokenState.LOCALLY_EXPIRED) {
            throw new IllegalStateException("Interaction token expired: " + currentToken);
        }
        if (state == AcknowledgementState.UNCERTAIN) {
            if (nowNanos - receivedNanos >= TOKEN_LIFETIME_NANOS) {
                tokenState = TokenState.LOCALLY_EXPIRED;
                throw new IllegalStateException("Interaction token expired locally");
            }
            if (opType == OpType.FOLLOWUP) {
                throw new IllegalStateException("Follow-ups are forbidden while state is UNCERTAIN");
            }
            return;
        }
        if (currentToken != TokenState.ACTIVE) {
            throw new IllegalStateException("Post-ACK operation requires ACTIVE token, got " + currentToken);
        }
        if (!isValidForState(opType, state)) {
            throw new IllegalStateException(
                    "Operation " + opType + " is illegal in state " + state);
        }
    }

    private static boolean isValidForState(OpType opType, AcknowledgementState state) {
        return switch (opType) {
            case EDIT, DELETE -> state == AcknowledgementState.DEFERRED_PUBLIC
                    || state == AcknowledgementState.DEFERRED_EPHEMERAL
                    || state == AcknowledgementState.DEFERRED_EDIT
                    || state == AcknowledgementState.REPLIED
                    || state == AcknowledgementState.UNCERTAIN;
            case FOLLOWUP -> state == AcknowledgementState.REPLIED
                    || state == AcknowledgementState.DELETED
                    || state == AcknowledgementState.DEFERRED_EDIT;
        };
    }

    private static AcknowledgementState projectState(OpType opType, AcknowledgementState current) {
        return switch (opType) {
            case EDIT -> AcknowledgementState.REPLIED;
            case DELETE -> AcknowledgementState.DELETED;
            case FOLLOWUP -> current;
        };
    }
}
