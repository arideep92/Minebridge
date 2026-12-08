package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.AutocompleteContext;
import com.minebridge.api.command.AutocompleteResponder;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.TokenState;
import com.minebridge.core.command.sync.ScopeKey;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Coordinates interaction deduplication, route resolution, extension gate admission,
 * asynchronous handler dispatch, absolute deadlines, and Phase 3B.3 fallbacks.
 */
public final class InteractionDispatcher {

    public static final long DEFAULT_SLASH_TIMEOUT_NANOS = 30_000_000_000L;
    public static final long AUTOCOMPLETE_SAFETY_MARGIN_NANOS = 500_000_000L;
    public static final long SLASH_ACK_DEADLINE_NANOS = 3_000_000_000L;

    public interface EmergencyResponder {
        void sendUnavailable();

        void sendBusy();

        void sendEmptyAutocomplete();
    }

    public interface DispatchObserver {
        DispatchObserver NOOP = new DispatchObserver() {};

        default void onDedupExhausted(boolean autocomplete) {}

        default void onRejected(String extensionId, boolean autocomplete, ExtensionDispatchGate.RejectionReason reason) {}

        default void onHandlerSuccess(String extensionId, boolean autocomplete, long durationNanos) {}

        default void onHandlerFailure(String extensionId, boolean autocomplete, Throwable error, long durationNanos) {}

        default void onHandlerTimeout(String extensionId, boolean autocomplete, long durationNanos) {}
    }

    public interface SlashRequest {
        long interactionId();

        ScopeKey scopeKey();

        String commandName();

        String subcommandGroup();

        String subcommandName();

        long receivedNanos();

        SlashCommandContext context();

        EmergencyResponder emergencyResponder();
    }

    public interface AutocompleteRequest {
        long interactionId();

        ScopeKey scopeKey();

        String commandName();

        String subcommandGroup();

        String subcommandName();

        String focusedOptionName();

        long receivedNanos();

        AutocompleteContext context();

        EmergencyResponder emergencyResponder();
    }

    private final CommandRouter router;
    private final InteractionDeduplicator deduplicator;
    private final Executor slashExecutor;
    private final Executor autocompleteExecutor;
    private final ScheduledExecutorService timeoutScheduler;
    private final long slashTimeoutNanos;
    private final LongSupplier nanoTimeSource;
    private final Map<String, ExtensionDispatchGate> gates = new ConcurrentHashMap<>();
    private volatile DispatchObserver observer = DispatchObserver.NOOP;

    public InteractionDispatcher(
            CommandRouter router,
            InteractionDeduplicator deduplicator,
            Executor slashExecutor,
            Executor autocompleteExecutor,
            ScheduledExecutorService timeoutScheduler) {
        this(
                router,
                deduplicator,
                slashExecutor,
                autocompleteExecutor,
                timeoutScheduler,
                DEFAULT_SLASH_TIMEOUT_NANOS,
                System::nanoTime);
    }

    public InteractionDispatcher(
            CommandRouter router,
            InteractionDeduplicator deduplicator,
            Executor slashExecutor,
            Executor autocompleteExecutor,
            ScheduledExecutorService timeoutScheduler,
            long slashTimeoutNanos,
            LongSupplier nanoTimeSource) {
        this.router = Objects.requireNonNull(router, "router must not be null");
        this.deduplicator = Objects.requireNonNull(deduplicator, "deduplicator must not be null");
        this.slashExecutor = Objects.requireNonNull(slashExecutor, "slashExecutor must not be null");
        this.autocompleteExecutor = Objects.requireNonNull(autocompleteExecutor, "autocompleteExecutor must not be null");
        this.timeoutScheduler = Objects.requireNonNull(timeoutScheduler, "timeoutScheduler must not be null");
        if (slashTimeoutNanos <= 0L) {
            throw new IllegalArgumentException("slashTimeoutNanos must be positive");
        }
        this.slashTimeoutNanos = slashTimeoutNanos;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
    }

    public void setObserver(DispatchObserver observer) {
        this.observer = Objects.requireNonNull(observer, "observer must not be null");
    }

    public ExtensionDispatchGate getOrCreateGate(String extensionId) {
        return gates.computeIfAbsent(extensionId, ExtensionDispatchGate::new);
    }

    public void registerGate(ExtensionDispatchGate gate) {
        gates.put(gate.getExtensionId(), gate);
    }

    public Map<String, ExtensionDispatchGate> getGates() {
        return Collections.unmodifiableMap(gates);
    }

    public void dispatchSlash(SlashRequest request) {
        long ackDeadlineNanos = request.receivedNanos() + SLASH_ACK_DEADLINE_NANOS;
        InteractionDeduplicator.AcquireOutcome dedup = deduplicator.tryAcquire(request.interactionId());
        if (dedup == InteractionDeduplicator.AcquireOutcome.DUPLICATE) {
            return;
        }
        if (dedup == InteractionDeduplicator.AcquireOutcome.CAPACITY_EXHAUSTED) {
            observer.onDedupExhausted(false);
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendBusy();
            }
            return;
        }

        Optional<CommandRouter.ResolvedSlashRoute> routeOpt = router.resolveSlash(
                request.scopeKey(),
                request.commandName(),
                request.subcommandGroup(),
                request.subcommandName());
        if (routeOpt.isEmpty()) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendUnavailable();
            }
            return;
        }

        CommandRouter.ResolvedSlashRoute route = routeOpt.get();
        ExtensionDispatchGate gate = gates.get(route.extensionId());
        if (gate == null) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendUnavailable();
            }
            return;
        }

        ExtensionDispatchGate.AdmissionResult admission = gate.tryAdmit(false, route.generation());
        if (!admission.admitted()) {
            observer.onRejected(route.extensionId(), false, admission.rejectionReason());
            if (!isPastDeadline(ackDeadlineNanos)) {
                if (admission.rejectionReason() == ExtensionDispatchGate.RejectionReason.BUSY) {
                    request.emergencyResponder().sendBusy();
                } else {
                    request.emergencyResponder().sendUnavailable();
                }
            }
            return;
        }

        ExtensionDispatchGate.AdmissionPermit permit = admission.permit();
        try {
            slashExecutor.execute(() -> executeSlash(route, request, permit));
        } catch (RejectedExecutionException rejected) {
            permit.release();
            observer.onRejected(route.extensionId(), false, ExtensionDispatchGate.RejectionReason.BUSY);
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendBusy();
            }
        }
    }

    public void dispatchAutocomplete(AutocompleteRequest request) {
        long ackDeadlineNanos = request.receivedNanos()
                + (SLASH_ACK_DEADLINE_NANOS - AUTOCOMPLETE_SAFETY_MARGIN_NANOS);
        InteractionDeduplicator.AcquireOutcome dedup = deduplicator.tryAcquire(request.interactionId());
        if (dedup == InteractionDeduplicator.AcquireOutcome.DUPLICATE) {
            return;
        }
        if (dedup == InteractionDeduplicator.AcquireOutcome.CAPACITY_EXHAUSTED) {
            observer.onDedupExhausted(true);
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendEmptyAutocomplete();
            }
            return;
        }

        Optional<CommandRouter.ResolvedAutocompleteRoute> routeOpt = router.resolveAutocomplete(
                request.scopeKey(),
                request.commandName(),
                request.subcommandGroup(),
                request.subcommandName(),
                request.focusedOptionName());
        if (routeOpt.isEmpty()) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendEmptyAutocomplete();
            }
            return;
        }

        CommandRouter.ResolvedAutocompleteRoute route = routeOpt.get();
        ExtensionDispatchGate gate = gates.get(route.extensionId());
        if (gate == null) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendEmptyAutocomplete();
            }
            return;
        }

        if (isPastDeadline(ackDeadlineNanos)) {
            return;
        }

        ExtensionDispatchGate.AdmissionResult admission = gate.tryAdmit(true, route.generation());
        if (!admission.admitted()) {
            observer.onRejected(route.extensionId(), true, admission.rejectionReason());
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendEmptyAutocomplete();
            }
            return;
        }

        ExtensionDispatchGate.AdmissionPermit permit = admission.permit();
        try {
            autocompleteExecutor.execute(() -> executeAutocomplete(route, request, ackDeadlineNanos, permit));
        } catch (RejectedExecutionException rejected) {
            permit.release();
            observer.onRejected(route.extensionId(), true, ExtensionDispatchGate.RejectionReason.BUSY);
            if (!isPastDeadline(ackDeadlineNanos)) {
                request.emergencyResponder().sendEmptyAutocomplete();
            }
        }
    }

    private void executeSlash(
            CommandRouter.ResolvedSlashRoute route,
            SlashRequest request,
            ExtensionDispatchGate.AdmissionPermit permit) {
        long startNanos = nanoTimeSource.getAsLong();
        SlashCommandContext context = request.context();
        InteractionResponder responder = context.getResponder();
        AtomicBoolean observationFinished = new AtomicBoolean(false);
        CompletionStage<Void> stage;
        try {
            stage = route.handler().handle(context);
        } catch (Throwable error) {
            permit.release();
            observationFinished.set(true);
            observer.onHandlerFailure(
                    route.extensionId(), false, error, nanoTimeSource.getAsLong() - startNanos);
            sendSlashFallbackIfPermitted(responder, "An internal error occurred while executing this command.");
            return;
        }

        if (stage == null) {
            permit.release();
            observationFinished.set(true);
            observer.onHandlerFailure(
                    route.extensionId(),
                    false,
                    new IllegalStateException("SlashCommandHandler returned null CompletionStage"),
                    nanoTimeSource.getAsLong() - startNanos);
            sendSlashFallbackIfPermitted(responder, "An internal error occurred while executing this command.");
            return;
        }

        ScheduledFuture<?> timeoutTask = timeoutScheduler.schedule(() -> {
            if (observationFinished.compareAndSet(false, true)) {
                sendSlashFallbackIfPermitted(responder, "Command execution timed out.");
                bestEffortCancel(stage);
                observer.onHandlerTimeout(
                        route.extensionId(), false, nanoTimeSource.getAsLong() - startNanos);
            }
        }, slashTimeoutNanos, TimeUnit.NANOSECONDS);

        // Permit is released ONLY when the actual handler stage terminates.
        stage.whenComplete((ignored, error) -> {
            timeoutTask.cancel(false);
            permit.release();
            long elapsed = nanoTimeSource.getAsLong() - startNanos;
            if (!observationFinished.compareAndSet(false, true)) {
                return;
            }
            if (error != null) {
                observer.onHandlerFailure(route.extensionId(), false, error, elapsed);
                sendSlashFallbackIfPermitted(responder, "An internal error occurred while executing this command.");
                return;
            }
            observer.onHandlerSuccess(route.extensionId(), false, elapsed);
            if (responder.getAcknowledgementState() == AcknowledgementState.PENDING
                    && responder.getAckDeadlineState() == AckDeadlineState.WITHIN_DEADLINE) {
                sendSlashFallbackIfPermitted(responder, "Command completed without a response.");
            }
        });
    }

    private void executeAutocomplete(
            CommandRouter.ResolvedAutocompleteRoute route,
            AutocompleteRequest request,
            long ackDeadlineNanos,
            ExtensionDispatchGate.AdmissionPermit permit) {
        long startNanos = nanoTimeSource.getAsLong();
        if (isPastDeadline(ackDeadlineNanos)) {
            permit.release();
            return;
        }

        AutocompleteContext context = request.context();
        AutocompleteResponder responder = context.getResponder();
        AtomicBoolean observationFinished = new AtomicBoolean(false);
        CompletionStage<Void> stage;
        try {
            stage = route.handler().handle(context);
        } catch (Throwable error) {
            permit.release();
            observationFinished.set(true);
            observer.onHandlerFailure(
                    route.extensionId(), true, error, nanoTimeSource.getAsLong() - startNanos);
            sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
            return;
        }

        if (stage == null) {
            permit.release();
            observationFinished.set(true);
            observer.onHandlerFailure(
                    route.extensionId(),
                    true,
                    new IllegalStateException("AutocompleteHandler returned null CompletionStage"),
                    nanoTimeSource.getAsLong() - startNanos);
            sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
            return;
        }

        long remainingNanos = Math.max(1L, ackDeadlineNanos - nanoTimeSource.getAsLong());
        ScheduledFuture<?> timeoutTask = timeoutScheduler.schedule(() -> {
            if (observationFinished.compareAndSet(false, true)) {
                observer.onHandlerTimeout(
                        route.extensionId(), true, nanoTimeSource.getAsLong() - startNanos);
                bestEffortCancel(stage);
            }
        }, remainingNanos, TimeUnit.NANOSECONDS);

        stage.whenComplete((ignored, error) -> {
            timeoutTask.cancel(false);
            permit.release();
            long elapsed = nanoTimeSource.getAsLong() - startNanos;
            if (!observationFinished.compareAndSet(false, true)) {
                return;
            }
            if (error != null) {
                observer.onHandlerFailure(route.extensionId(), true, error, elapsed);
                sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
                return;
            }
            observer.onHandlerSuccess(route.extensionId(), true, elapsed);
            sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
        });
    }

    private void sendSlashFallbackIfPermitted(InteractionResponder responder, String message) {
        AcknowledgementState state = responder.getAcknowledgementState();
        if (state == AcknowledgementState.PENDING
                && responder.getAckDeadlineState() == AckDeadlineState.WITHIN_DEADLINE) {
            try {
                responder.reply(CommandReply.text(message), ResponseVisibility.EPHEMERAL);
            } catch (IllegalStateException ignored) {
                // Concurrent ACK or deadline elapsed
            }
        } else if ((state == AcknowledgementState.DEFERRED_PUBLIC
                || state == AcknowledgementState.DEFERRED_EPHEMERAL)
                && responder.getTokenState() == TokenState.ACTIVE) {
            try {
                responder.editOriginal(CommandReply.text(message));
            } catch (IllegalStateException ignored) {
                // Concurrent edit or token expired
            }
        }
    }

    private void sendAutocompleteFallbackIfPermitted(
            AutocompleteResponder responder, long ackDeadlineNanos) {
        if (!isPastDeadline(ackDeadlineNanos)
                && responder.getAcknowledgementState() == AcknowledgementState.PENDING
                && responder.getAckDeadlineState() == AckDeadlineState.WITHIN_DEADLINE) {
            try {
                responder.respond(List.of());
            } catch (IllegalStateException ignored) {
                // Concurrent ACK or deadline elapsed
            }
        }
    }

    private static void bestEffortCancel(CompletionStage<Void> stage) {
        try {
            CompletableFuture<Void> cf = stage.toCompletableFuture();
            if (cf != null) {
                cf.cancel(false);
            }
        } catch (UnsupportedOperationException ignored) {
            // Custom CompletionStage implementations may not support toCompletableFuture()
        }
    }

    private boolean isPastDeadline(long deadlineNanos) {
        return nanoTimeSource.getAsLong() - deadlineNanos >= 0L;
    }
}
