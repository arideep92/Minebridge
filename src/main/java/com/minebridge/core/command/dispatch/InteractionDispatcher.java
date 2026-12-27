package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.AutocompleteContext;
import com.minebridge.api.command.AutocompleteResponder;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.TokenState;
import com.minebridge.api.component.ButtonInteractionContext;
import com.minebridge.api.component.ButtonInteractionHandler;
import com.minebridge.api.component.ComponentResponder;
import com.minebridge.api.component.ModalSubmitContext;
import com.minebridge.api.component.ModalSubmitHandler;
import com.minebridge.api.component.SelectMenuInteractionContext;
import com.minebridge.api.component.SelectMenuInteractionHandler;
import com.minebridge.core.command.component.ComponentRouter;
import com.minebridge.core.command.component.ComponentWireIdCodec;
import com.minebridge.core.command.sync.ScopeKey;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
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

    /**
     * How far before the Discord initial-response deadline Core fires its safety defer.
     * Mirrors {@link AckAssurance#SLASH_ACK_SAFETY_MARGIN_NANOS}.
     */
    private static final long ACK_ASSURANCE_MARGIN_NANOS = AckAssurance.SLASH_ACK_SAFETY_MARGIN_NANOS;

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

        default void onDeliveryFailure(String extensionId, boolean autocomplete, InteractionFailureReason reason) {}

        /**
         * Called when Core had to acknowledge an interaction on the owning extension's behalf
         * because the handler missed Discord's initial-response deadline.
         */
        default void onAckAssuranceUsed(String extensionId, boolean autocomplete) {}

        /**
         * Called when Core's safety acknowledgement could not help because Discord's
         * initial-response deadline had already elapsed.
         */
        default void onAckAssuranceDeadlineElapsed(String extensionId, boolean autocomplete) {}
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

    public interface ComponentRequest<C> {
        long interactionId();

        String wireCustomId();

        long receivedNanos();

        ComponentResponder responder();

        C buildContext(String localId, String matchedRoute);

        EmergencyResponder emergencyResponder();
    }

    public interface ModalRequest {
        long interactionId();

        String wireCustomId();

        long receivedNanos();

        InteractionResponder responder();

        ModalSubmitContext buildContext(String localId, String matchedRoute);

        EmergencyResponder emergencyResponder();
    }

    private final CommandRouter router;
    private volatile ComponentRouter componentRouter;
    private final InteractionDeduplicator deduplicator;
    private final Executor slashExecutor;
    private final Executor autocompleteExecutor;
    private final ScheduledExecutorService timeoutScheduler;
    private final long slashTimeoutNanos;
    private final LongSupplier nanoTimeSource;
    private final Map<String, ExtensionDispatchGate> gates = new ConcurrentHashMap<>();
    private final Set<InFlightExecution> activeExecutions = ConcurrentHashMap.newKeySet();
    private final AckAssurance ackAssurance;
    private volatile boolean detachedOnShutdown;
    private volatile DispatchObserver observer = DispatchObserver.NOOP;

    private static final class InFlightExecution {
        final String extensionId;
        final CompletionStage<Void> stage;
        final AtomicBoolean observationFinished;
        volatile ScheduledFuture<?> timeoutTask;
        volatile ScheduledFuture<?> ackSafetyTask;

        InFlightExecution(
                String extensionId,
                CompletionStage<Void> stage,
                AtomicBoolean observationFinished) {
            this.extensionId = extensionId;
            this.stage = stage;
            this.observationFinished = observationFinished;
        }
    }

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
        this.ackAssurance = new AckAssurance(this::reportAckAssuranceOutcome);
    }

    private void reportAckAssuranceOutcome(
            AckAssurance.Outcome outcome, String operationLabel, String extensionId) {
        switch (outcome) {
            case ACKNOWLEDGED_BY_CORE -> {
                // The handler missed Discord's deadline; Core preserved the interaction.
                observer.onAckAssuranceUsed(extensionId, false);
            }
            case DEADLINE_ELAPSED -> observer.onAckAssuranceDeadlineElapsed(extensionId, false);
            default -> {
                // ALREADY_ACKNOWLEDGED, RACE_LOST and FAILED need no report: either the
                // handler owns the response, or nothing could have been delivered.
            }
        }
    }

    public void setObserver(DispatchObserver observer) {
        this.observer = Objects.requireNonNull(observer, "observer must not be null");
    }

    public void setComponentRouter(ComponentRouter componentRouter) {
        this.componentRouter = componentRouter;
    }

    /**
     * Step 5 shutdown hook: detaches Core observation from all outstanding handler stages
     * and best-effort cancels outstanding futures and timeout tasks without blocking.
     * Late handler completions remain safe and still release their {@link ExtensionDispatchGate.AdmissionPermit}.
     */
    public int detachAndCancelStragglers() {
        detachedOnShutdown = true;
        int detachedCount = 0;
        for (InFlightExecution exec : activeExecutions) {
            if (exec.observationFinished.compareAndSet(false, true)) {
                detachedCount++;
            }
            ScheduledFuture<?> task = exec.timeoutTask;
            if (task != null) {
                try {
                    task.cancel(false);
                } catch (RuntimeException ignored) {
                    // Best-effort timeout cancellation during shutdown
                }
            }
            ScheduledFuture<?> safetyTask = exec.ackSafetyTask;
            if (safetyTask != null) {
                try {
                    safetyTask.cancel(false);
                } catch (RuntimeException ignored) {
                    // Best-effort ACK-safety cancellation during shutdown
                }
            }
            bestEffortCancel(exec.stage);
        }
        activeExecutions.clear();
        return detachedCount;
    }

    /**
     * Detaches Core observation and best-effort cancels outstanding handler futures and timeout
     * tasks belonging to {@code extensionId} without affecting other extensions or global shutdown state.
     */
    public int detachAndCancelStragglers(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        int detachedCount = 0;
        for (InFlightExecution exec : activeExecutions) {
            if (!extensionId.equals(exec.extensionId)) {
                continue;
            }
            if (activeExecutions.remove(exec)) {
                if (exec.observationFinished.compareAndSet(false, true)) {
                    detachedCount++;
                }
                ScheduledFuture<?> task = exec.timeoutTask;
                if (task != null) {
                    try {
                        task.cancel(false);
                    } catch (RuntimeException ignored) {
                    }
                }
                ScheduledFuture<?> safetyTask = exec.ackSafetyTask;
                if (safetyTask != null) {
                    try {
                        safetyTask.cancel(false);
                    } catch (RuntimeException ignored) {
                    }
                }
                bestEffortCancel(exec.stage);
            }
        }
        return detachedCount;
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

    public void dispatchButton(ComponentRequest<ButtonInteractionContext> request) {
        dispatchRoutedComponent(
                request.interactionId(),
                request.wireCustomId(),
                request.receivedNanos(),
                request.responder(),
                request.emergencyResponder(),
                (cr, extId, localId) -> cr.resolveButton(extId, localId),
                (route, localId) -> route.handler().handle(request.buildContext(localId, route.matchedRoute())));
    }

    public void dispatchSelectMenu(ComponentRequest<SelectMenuInteractionContext> request) {
        dispatchRoutedComponent(
                request.interactionId(),
                request.wireCustomId(),
                request.receivedNanos(),
                request.responder(),
                request.emergencyResponder(),
                (cr, extId, localId) -> cr.resolveSelectMenu(extId, localId),
                (route, localId) -> route.handler().handle(request.buildContext(localId, route.matchedRoute())));
    }

    public void dispatchModal(ModalRequest request) {
        dispatchRoutedComponent(
                request.interactionId(),
                request.wireCustomId(),
                request.receivedNanos(),
                request.responder(),
                request.emergencyResponder(),
                (cr, extId, localId) -> cr.resolveModal(extId, localId),
                (route, localId) -> route.handler().handle(request.buildContext(localId, route.matchedRoute())));
    }

    @FunctionalInterface
    private interface ComponentRouteResolver<H> {
        Optional<ComponentRouter.ResolvedRoute<H>> resolve(ComponentRouter router, String extensionId, String localId);
    }

    @FunctionalInterface
    private interface ComponentStageInvoker<H> {
        CompletionStage<Void> invoke(ComponentRouter.ResolvedRoute<H> route, String localId);
    }

    private <H> void dispatchRoutedComponent(
            long interactionId,
            String wireCustomId,
            long receivedNanos,
            InteractionResponder responder,
            EmergencyResponder emergencyResponder,
            ComponentRouteResolver<H> resolver,
            ComponentStageInvoker<H> invoker) {
        long ackDeadlineNanos = receivedNanos + SLASH_ACK_DEADLINE_NANOS;
        InteractionDeduplicator.AcquireOutcome dedup = deduplicator.tryAcquire(interactionId);
        if (dedup == InteractionDeduplicator.AcquireOutcome.DUPLICATE) {
            return;
        }
        if (dedup == InteractionDeduplicator.AcquireOutcome.CAPACITY_EXHAUSTED) {
            observer.onDedupExhausted(false);
            if (!isPastDeadline(ackDeadlineNanos)) {
                emergencyResponder.sendBusy();
            }
            return;
        }

        ComponentRouter cr = this.componentRouter;
        Optional<ComponentWireIdCodec.ParsedWireId> parsedOpt = ComponentWireIdCodec.parse(wireCustomId);
        if (cr == null || parsedOpt.isEmpty()) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                emergencyResponder.sendUnavailable();
            }
            return;
        }

        ComponentWireIdCodec.ParsedWireId parsed = parsedOpt.get();
        Optional<ComponentRouter.ResolvedRoute<H>> routeOpt =
                resolver.resolve(cr, parsed.extensionId(), parsed.localId());
        if (routeOpt.isEmpty()) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                emergencyResponder.sendUnavailable();
            }
            return;
        }

        ComponentRouter.ResolvedRoute<H> route = routeOpt.get();
        ExtensionDispatchGate gate = gates.get(route.extensionId());
        if (gate == null) {
            if (!isPastDeadline(ackDeadlineNanos)) {
                emergencyResponder.sendUnavailable();
            }
            return;
        }

        ExtensionDispatchGate.AdmissionResult admission = gate.tryAdmit(false, route.generation());
        if (!admission.admitted()) {
            observer.onRejected(route.extensionId(), false, admission.rejectionReason());
            if (!isPastDeadline(ackDeadlineNanos)) {
                if (admission.rejectionReason() == ExtensionDispatchGate.RejectionReason.BUSY) {
                    emergencyResponder.sendBusy();
                } else {
                    emergencyResponder.sendUnavailable();
                }
            }
            return;
        }

        ExtensionDispatchGate.AdmissionPermit permit = admission.permit();
        String componentLabel = parsed.localId();
        try {
            slashExecutor.execute(() -> executeInteractiveStage(
                    route.extensionId(),
                    responder,
                    permit,
                    () -> invoker.invoke(route, parsed.localId()),
                    nanoTimeSource.getAsLong(),
                    receivedNanos + SLASH_ACK_DEADLINE_NANOS,
                    componentLabel));
        } catch (RejectedExecutionException rejected) {
            permit.release();
            observer.onRejected(route.extensionId(), false, ExtensionDispatchGate.RejectionReason.BUSY);
            if (!isPastDeadline(ackDeadlineNanos)) {
                emergencyResponder.sendBusy();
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
        executeInteractiveStage(
                route.extensionId(),
                responder,
                permit,
                () -> route.handler().handle(context),
                startNanos,
                request.receivedNanos() + SLASH_ACK_DEADLINE_NANOS,
                request.commandName());
    }

    private void executeInteractiveStage(
            String extensionId,
            InteractionResponder responder,
            ExtensionDispatchGate.AdmissionPermit permit,
            java.util.function.Supplier<CompletionStage<Void>> handlerCall) {
        executeInteractiveStage(extensionId, responder, permit, handlerCall,
                nanoTimeSource.getAsLong(), 0L, "<slash>");
    }

    private void executeInteractiveStage(
            String extensionId,
            InteractionResponder responder,
            ExtensionDispatchGate.AdmissionPermit permit,
            java.util.function.Supplier<CompletionStage<Void>> handlerCall,
            long startNanos,
            long ackDeadlineNanos,
            String operationLabel) {
        if (responder instanceof CoreInteractionResponder coreResponder) {
            coreResponder.bindExtensionId(extensionId);
            coreResponder.setDeliveryFailureObserver(
                    reason -> observer.onDeliveryFailure(extensionId, false, reason));
        }
        AtomicBoolean observationFinished = new AtomicBoolean(false);
        CompletionStage<Void> stage;
        try {
            stage = handlerCall.get();
        } catch (Throwable error) {
            permit.release();
            observationFinished.set(true);
            if (!detachedOnShutdown && !isDeliveryException(error)) {
                observer.onHandlerFailure(
                        extensionId, false, error, nanoTimeSource.getAsLong() - startNanos);
            }
            if (!detachedOnShutdown) {
                sendSlashFallbackIfPermitted(responder, "An internal error occurred while executing this command.");
            }
            return;
        }

        if (stage == null) {
            permit.release();
            observationFinished.set(true);
            if (!detachedOnShutdown) {
                observer.onHandlerFailure(
                        extensionId,
                        false,
                        new IllegalStateException("Handler returned null CompletionStage"),
                        nanoTimeSource.getAsLong() - startNanos);
                sendSlashFallbackIfPermitted(responder, "An internal error occurred while executing this command.");
            }
            return;
        }

        InFlightExecution execution = new InFlightExecution(extensionId, stage, observationFinished);
        activeExecutions.add(execution);
        if (detachedOnShutdown) {
            activeExecutions.remove(execution);
            observationFinished.compareAndSet(false, true);
            bestEffortCancel(stage);
            stage.whenComplete((ignored, error) -> permit.release());
            return;
        }

        ScheduledFuture<?> timeoutTask = timeoutScheduler.schedule(() -> {
            if (!detachedOnShutdown && observationFinished.compareAndSet(false, true)) {
                sendSlashFallbackIfPermitted(responder, "Command execution timed out.");
                bestEffortCancel(stage);
                observer.onHandlerTimeout(
                        extensionId, false, nanoTimeSource.getAsLong() - startNanos);
            }
        }, slashTimeoutNanos, TimeUnit.NANOSECONDS);
        execution.timeoutTask = timeoutTask;

        // ACK assurance: if the handler has not acknowledged before Discord's deadline, Core
        // defers ephemerally on its behalf so the interaction is not lost to Discord 10062.
        // This is a no-op whenever the handler already acknowledged in time.
        long safetyDelayNanos = (ackDeadlineNanos - ACK_ASSURANCE_MARGIN_NANOS)
                - nanoTimeSource.getAsLong();
        if (ackDeadlineNanos > 0L && safetyDelayNanos > 0L) {
            execution.ackSafetyTask = timeoutScheduler.schedule(() -> {
                if (detachedOnShutdown) {
                    return;
                }
                try {
                    ackAssurance.trySafetyDefer(responder, operationLabel, extensionId);
                } catch (RuntimeException ignored) {
                    // The safety defer must never destabilise dispatch.
                }
            }, safetyDelayNanos, TimeUnit.NANOSECONDS);
        }

        if (detachedOnShutdown) {
            timeoutTask.cancel(false);
            ScheduledFuture<?> safety = execution.ackSafetyTask;
            if (safety != null) {
                safety.cancel(false);
            }
            activeExecutions.remove(execution);
            observationFinished.compareAndSet(false, true);
            bestEffortCancel(stage);
        }

        // Permit is released ONLY when the actual handler stage terminates.
        stage.whenComplete((ignored, error) -> {
            activeExecutions.remove(execution);
            timeoutTask.cancel(false);
            ScheduledFuture<?> safetyOnCompletion = execution.ackSafetyTask;
            if (safetyOnCompletion != null) {
                safetyOnCompletion.cancel(false);
            }
            permit.release();
            long elapsed = nanoTimeSource.getAsLong() - startNanos;
            if (detachedOnShutdown || !observationFinished.compareAndSet(false, true)) {
                return;
            }
            if (error != null) {
                if (!isDeliveryException(error)) {
                    observer.onHandlerFailure(extensionId, false, error, elapsed);
                    sendSlashFallbackIfPermitted(responder, "An internal error occurred while executing this command.");
                }
                return;
            }
            observer.onHandlerSuccess(extensionId, false, elapsed);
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
        if (responder instanceof CoreAutocompleteResponder coreResponder) {
            coreResponder.setDeliveryFailureObserver(
                    reason -> observer.onDeliveryFailure(route.extensionId(), true, reason));
        }
        AtomicBoolean observationFinished = new AtomicBoolean(false);
        CompletionStage<Void> stage;
        try {
            stage = route.handler().handle(context);
        } catch (Throwable error) {
            permit.release();
            observationFinished.set(true);
            if (!detachedOnShutdown && !isDeliveryException(error)) {
                observer.onHandlerFailure(
                        route.extensionId(), true, error, nanoTimeSource.getAsLong() - startNanos);
            }
            if (!detachedOnShutdown) {
                sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
            }
            return;
        }

        if (stage == null) {
            permit.release();
            observationFinished.set(true);
            if (!detachedOnShutdown) {
                observer.onHandlerFailure(
                        route.extensionId(),
                        true,
                        new IllegalStateException("AutocompleteHandler returned null CompletionStage"),
                        nanoTimeSource.getAsLong() - startNanos);
                sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
            }
            return;
        }

        InFlightExecution execution = new InFlightExecution(route.extensionId(), stage, observationFinished);
        activeExecutions.add(execution);
        if (detachedOnShutdown) {
            activeExecutions.remove(execution);
            observationFinished.compareAndSet(false, true);
            bestEffortCancel(stage);
            stage.whenComplete((ignored, error) -> permit.release());
            return;
        }

        long remainingNanos = Math.max(1L, ackDeadlineNanos - nanoTimeSource.getAsLong());
        ScheduledFuture<?> timeoutTask = timeoutScheduler.schedule(() -> {
            if (!detachedOnShutdown && observationFinished.compareAndSet(false, true)) {
                observer.onHandlerTimeout(
                        route.extensionId(), true, nanoTimeSource.getAsLong() - startNanos);
                bestEffortCancel(stage);
            }
        }, remainingNanos, TimeUnit.NANOSECONDS);
        execution.timeoutTask = timeoutTask;

        // Autocomplete cannot be deferred like a slash command, but it MUST be answered
        // within the deadline. Reply with empty choices before Discord expires the token.
        long autocompleteSafetyDelayNanos = (ackDeadlineNanos - ACK_ASSURANCE_MARGIN_NANOS)
                - nanoTimeSource.getAsLong();
        if (autocompleteSafetyDelayNanos > 0L) {
            execution.ackSafetyTask = timeoutScheduler.schedule(() -> {
                if (detachedOnShutdown) {
                    return;
                }
                if (responder.getAcknowledgementState() == AcknowledgementState.PENDING
                        && responder.getAckDeadlineState() == AckDeadlineState.WITHIN_DEADLINE) {
                    try {
                        responder.respond(List.of());
                    } catch (RuntimeException ignored) {
                        // Handler already replied or deadline raced ahead; nothing to do.
                    }
                }
            }, autocompleteSafetyDelayNanos, TimeUnit.NANOSECONDS);
        }

        if (detachedOnShutdown) {
            timeoutTask.cancel(false);
            ScheduledFuture<?> safety = execution.ackSafetyTask;
            if (safety != null) {
                safety.cancel(false);
            }
            activeExecutions.remove(execution);
            observationFinished.compareAndSet(false, true);
            bestEffortCancel(stage);
        }

        stage.whenComplete((ignored, error) -> {
            activeExecutions.remove(execution);
            timeoutTask.cancel(false);
            ScheduledFuture<?> safetyOnCompletion = execution.ackSafetyTask;
            if (safetyOnCompletion != null) {
                safetyOnCompletion.cancel(false);
            }
            permit.release();
            long elapsed = nanoTimeSource.getAsLong() - startNanos;
            if (detachedOnShutdown || !observationFinished.compareAndSet(false, true)) {
                return;
            }
            if (error != null) {
                if (!isDeliveryException(error)) {
                    observer.onHandlerFailure(route.extensionId(), true, error, elapsed);
                    sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
                }
                return;
            }
            observer.onHandlerSuccess(route.extensionId(), true, elapsed);
            sendAutocompleteFallbackIfPermitted(responder, ackDeadlineNanos);
        });
    }

    /**
     * Delivers a user-facing fallback message, never issuing a second initial
     * acknowledgement. Reports whether the fallback actually reached the user so callers can
     * distinguish "message delivered" from "interaction was already terminal".
     */
    private void sendSlashFallbackIfPermitted(InteractionResponder responder, String message) {
        AcknowledgementState state = responder.getAcknowledgementState();
        switch (state) {
            case PENDING:
                if (responder.getAckDeadlineState() == AckDeadlineState.WITHIN_DEADLINE) {
                    try {
                        responder.reply(CommandReply.text(message), ResponseVisibility.EPHEMERAL);
                    } catch (IllegalStateException ignored) {
                        // Concurrent ACK or deadline elapsed: the handler owns the response.
                    }
                }
                // Deadline already elapsed: the token is invalid and no reply is possible.
                return;
            case INITIAL_ACK_IN_FLIGHT:
                // An initial acknowledgement is in flight. Issuing another would be a second
                // initial ACK, which Discord always rejects. Nothing safe can be delivered here.
                return;
            case DEFERRED_PUBLIC:
            case DEFERRED_EPHEMERAL:
            case DEFERRED_EDIT:
                if (responder.getTokenState() == TokenState.ACTIVE) {
                    try {
                        responder.editOriginal(CommandReply.text(message));
                    } catch (IllegalStateException ignored) {
                        // Concurrent edit or token expired: message cannot be delivered.
                    }
                }
                return;
            case UNCERTAIN:
                // Best-effort recovery only when Discord has not said the token is dead.
                if (responder.getTokenState() != TokenState.DISCORD_EXPIRED
                        && responder.getTokenState() != TokenState.LOCALLY_EXPIRED) {
                    try {
                        responder.editOriginal(CommandReply.text(message));
                    } catch (IllegalStateException ignored) {
                        // State forbids editing.
                    }
                }
                return;
            default:
                // REPLIED, MODAL_SHOWN, DELETED: a response already exists.
                return;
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
        } catch (RuntimeException ignored) {
            // Custom CompletionStage implementations may not support toCompletableFuture() or cancel()
        }
    }

    private static boolean isDeliveryException(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof InteractionDeliveryException) {
                return true;
            }
            if (current instanceof CompletionException || current instanceof ExecutionException) {
                current = current.getCause();
            } else {
                break;
            }
        }
        return false;
    }

    private boolean isPastDeadline(long deadlineNanos) {
        return nanoTimeSource.getAsLong() - deadlineNanos >= 0L;
    }
}
