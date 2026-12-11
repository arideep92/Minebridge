package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordGuild;
import com.minebridge.api.command.DiscordLocale;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.AutocompleteContext;
import com.minebridge.api.command.AutocompleteResponder;
import com.minebridge.api.command.FocusedOptionValue;
import com.minebridge.core.command.sync.ScopeKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies dispatcher execution guarantees end-to-end with controlled executors and fakes.
 * These tests exercise the interaction lifecycle from dispatch through to the responder's
 * state machine; they are unit tests, not Discord integration tests.
 */
class DispatcherAckLifecycleTest {

    private static final long T0 = 1_000_000L;

    private static final class FakeClock implements java.util.function.LongSupplier {
        final AtomicLong now = new AtomicLong(T0);

        @Override public long getAsLong() {
            return now.get();
        }
    }

    private InteractionDispatcher newDispatcher(
            CommandRouter router,
            ExecutorService handlerExecutor,
            ScheduledExecutorService timeoutScheduler,
            FakeClock clock) {
        return new InteractionDispatcher(
                router,
                new InteractionDeduplicator(),
                handlerExecutor,
                handlerExecutor,
                timeoutScheduler,
                InteractionDispatcher.DEFAULT_SLASH_TIMEOUT_NANOS,
                clock);
    }

    private static CommandRouter routerFor(
            String commandName, String extensionId,
            java.util.function.Function<SlashCommandContext, CompletableFuture<Void>> handler) {
        CommandRouter router = new CommandRouter();
        router.publishSnapshot(Map.of(
                ScopeKey.global(), Map.of(commandName,
                        CommandRouter.RoutedCommand.from(extensionId, 1L,
                                SlashCommandDefinition.builder()
                                        .name(commandName)
                                        .description("test handler")
                                        .scope(CommandScope.global())
                                        .handler(ctx -> handler.apply(ctx))
                                        .build()))));
        return router;
    }

    private static InteractionDispatcher.SlashRequest slashRequest(
            String commandName,
            long receivedNanos,
            CoreInteractionResponder responder) {
        DiscordUser user = new DiscordUser(1L, "steve", Optional.empty(), false);
        SlashCommandContext context = new SlashCommandContext() {
            @Override public long getInteractionId() { return 1L; }
            @Override public String getCommandName() { return commandName; }
            @Override public Optional<String> getSubcommandGroup() { return Optional.empty(); }
            @Override public Optional<String> getSubcommandName() { return Optional.empty(); }
            @Override public CommandScope getScope() { return CommandScope.global(); }
            @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() {
                return Optional.empty();
            }
            @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() {
                return Optional.empty();
            }
            @Override public InteractionActor getActor() {
                return new InteractionActor(user, Optional.empty());
            }
            @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordChannel> getChannel() {
                return Optional.empty();
            }
            @Override public String getInteractionLocaleTag() { return "en-US"; }
            @Override public Optional<DiscordLocale> getInteractionLocale() {
                return Optional.of(DiscordLocale.ENGLISH_US);
            }
            @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
            @Override public Optional<DiscordLocale> getGuildLocale() { return Optional.empty(); }
            @Override public Instant getCreatedAt() { return Instant.EPOCH; }
            @Override public InteractionResponder getResponder() { return responder; }
            @Override public Map<String, com.minebridge.api.command.CommandOptionValue> getOptions() {
                return Map.of();
            }
        };
        return new InteractionDispatcher.SlashRequest() {
            @Override public long interactionId() { return receivedNanos; }
            @Override public ScopeKey scopeKey() { return ScopeKey.global(); }
            @Override public String commandName() { return commandName; }
            @Override public String subcommandGroup() { return null; }
            @Override public String subcommandName() { return null; }
            @Override public long receivedNanos() { return receivedNanos; }
            @Override public SlashCommandContext context() { return context; }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() {
                return new InteractionDispatcher.EmergencyResponder() {
                    @Override public void sendUnavailable() {}
                    @Override public void sendBusy() {}
                    @Override public void sendEmptyAutocomplete() {}
                };
            }
        };
    }

    // ------------------------------------------------------------------
    // Handler failure isolation
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a handler exception is captured at the dispatcher boundary and reported once")
    void handlerExceptionIsCapturedAndReported() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        CommandRouter router = routerFor("boom", "ext-boom", ctx -> {
            throw new IllegalStateException("handler exploded");
        });
        InteractionDispatcher dispatcher = newDispatcher(router, executor, scheduler, clock);
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<Throwable> reportedError = new AtomicReference<>();
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
            @Override
            public void onHandlerFailure(
                    String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
                reportedError.set(error);
                reported.countDown();
            }
        });

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), clock.now.get(), clock);
        dispatcher.getOrCreateGate("ext-boom").enable(1L);
        dispatcher.dispatchSlash(slashRequest("boom", clock.now.get(), responder));

        assertTrue(reported.await(5L, TimeUnit.SECONDS),
                "the dispatcher must observe the handler failure");
        assertNotNull(reportedError.get());
        assertTrue(reportedError.get() instanceof IllegalStateException
                || reportedError.get().getCause() instanceof IllegalStateException);

        dispatcher.detachAndCancelStragglers();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("a handler returning null CompletionStage is reported instead of hanging")
    void nullHandlerStageIsReported() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        CommandRouter router = routerFor("nullstage", "ext-null", ctx -> null);
        InteractionDispatcher dispatcher = newDispatcher(router, executor, scheduler, clock);
        CountDownLatch reported = new CountDownLatch(1);
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
            @Override
            public void onHandlerFailure(
                    String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
                reported.countDown();
            }
        });

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), clock.now.get(), clock);
        dispatcher.getOrCreateGate("ext-null").enable(1L);
        dispatcher.dispatchSlash(slashRequest("nullstage", clock.now.get(), responder));

        assertTrue(reported.await(5L, TimeUnit.SECONDS));

        dispatcher.detachAndCancelStragglers();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("an async handler failure is not lost; the observer receives it")
    void asyncHandlerFailureIsNotLost() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        CommandRouter router = routerFor("asyncfail", "ext-async", ctx ->
                CompletableFuture.failedFuture(new IllegalStateException("async boom")));
        InteractionDispatcher dispatcher = newDispatcher(router, executor, scheduler, clock);
        CountDownLatch reported = new CountDownLatch(1);
        AtomicReference<Throwable> reportedError = new AtomicReference<>();
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
            @Override
            public void onHandlerFailure(
                    String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
                reportedError.set(error);
                reported.countDown();
            }
        });

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), clock.now.get(), clock);
        dispatcher.getOrCreateGate("ext-async").enable(1L);
        dispatcher.dispatchSlash(slashRequest("asyncfail", clock.now.get(), responder));

        assertTrue(reported.await(5L, TimeUnit.SECONDS));
        assertNotNull(reportedError.get());

        dispatcher.detachAndCancelStragglers();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("a duplicate interaction delivery is not dispatched twice")
    void duplicateInteractionIsRejected() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        AtomicInteger invocations = new AtomicInteger(0);
        CommandRouter router = routerFor("dup", "ext-dup", ctx -> {
            invocations.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });
        InteractionDispatcher dispatcher = newDispatcher(router, executor, scheduler, clock);
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {});

        long sameId = clock.now.get();
        dispatcher.getOrCreateGate("ext-dup").enable(1L);
        for (int i = 0; i < 5; i++) {
            CoreInteractionResponder responder = new CoreInteractionResponder(
                    new FakeTransport(), sameId, clock);
            dispatcher.dispatchSlash(slashRequest("dup", sameId, responder));
        }

        Thread.sleep(150L);
        assertTrue(invocations.get() <= 1,
                "at most one dispatch is permitted per interaction id, got " + invocations.get());

        dispatcher.detachAndCancelStragglers();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("a gate that is disabled rejects admission while a healthy gate accepts")
    void disabledGateIsRejectedButHealthyGateAdmits() {
        ExtensionDispatchGate disabled = new ExtensionDispatchGate("disabled");
        ExtensionDispatchGate healthy = new ExtensionDispatchGate("healthy");
        disabled.enable(1L);
        healthy.enable(1L);
        disabled.beginDisable();
        disabled.markDisabled();

        assertSame(ExtensionDispatchGate.RejectionReason.UNAVAILABLE,
                disabled.tryAdmit(false, 1L).rejectionReason());
        assertTrue(healthy.tryAdmit(false, 1L).admitted());
    }

    @Test
    @DisplayName("a permission or gate rejection is reported distinctly from a handler failure")
    void gateRejectionIsNotAHandlerFailure() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        CommandRouter router = routerFor("blocked", "ext-blocked", ctx ->
                CompletableFuture.completedFuture(null));
        InteractionDispatcher dispatcher = newDispatcher(router, executor, scheduler, clock);

        CountDownLatch rejected = new CountDownLatch(1);
        AtomicReference<ExtensionDispatchGate.RejectionReason> rejection =
                new AtomicReference<>();
        AtomicBoolean handlerFailed = new AtomicBoolean(false);
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
            @Override
            public void onRejected(
                    String extensionId, boolean autocomplete,
                    ExtensionDispatchGate.RejectionReason reason) {
                rejection.set(reason);
                rejected.countDown();
            }

            @Override
            public void onHandlerFailure(
                    String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
                handlerFailed.set(true);
            }
        });

        ExtensionDispatchGate gate = dispatcher.getOrCreateGate("ext-blocked");
        gate.beginDisable();
        gate.markDisabled();

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), clock.now.get(), clock);
        dispatcher.dispatchSlash(slashRequest("blocked", clock.now.get(), responder));

        assertTrue(rejected.await(2L, TimeUnit.SECONDS));
        assertSame(ExtensionDispatchGate.RejectionReason.UNAVAILABLE, rejection.get());
        assertTrue(!handlerFailed.get(), "a gate rejection is not a handler failure");

        dispatcher.detachAndCancelStragglers();
        executor.shutdownNow();
        scheduler.shutdownNow();
    }

    @Test
    @DisplayName("an expired interaction is not delivered as a handler failure")
    void expiredInteractionIsNotAHandlerFailure() throws Exception {
        FakeTransport transport = new FakeTransport();
        transport.initialResult = InteractionTransport.TransportResult.unknownInteraction("10062", null);
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + 100L);

        java.util.concurrent.CompletionException failure =
                org.junit.jupiter.api.Assertions.assertThrows(
                        java.util.concurrent.CompletionException.class,
                        () -> responder.reply(CommandReply.text("x"), ResponseVisibility.PUBLIC)
                                .toCompletableFuture().join());
        assertSame(InteractionFailureReason.INTERACTION_EXPIRED,
                ((com.minebridge.api.command.InteractionDeliveryException) failure.getCause())
                        .getReason());
        assertSame(com.minebridge.api.command.TokenState.DISCORD_EXPIRED, responder.getTokenState());
    }

    @Test
    @DisplayName("handler timeout is reported distinctly from a handler exception")
    void handlerTimeoutIsReportedDistinctly() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        CompletableFuture<Void> never = new CompletableFuture<>();
        CommandRouter router = routerFor("hangs", "ext-hangs", ctx -> never);
        InteractionDispatcher dispatcher = new InteractionDispatcher(
                router, new InteractionDeduplicator(), executor, executor, scheduler,
                100L * 1_000_000L, clock); // 100ms handler timeout

        CountDownLatch timedOut = new CountDownLatch(1);
        AtomicBoolean handlerFailed = new AtomicBoolean(false);
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
            @Override
            public void onHandlerTimeout(String extensionId, boolean autocomplete, long durationNanos) {
                timedOut.countDown();
            }

            @Override
            public void onHandlerFailure(
                    String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
                handlerFailed.set(true);
            }
        });

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), clock.now.get(), clock);
        dispatcher.getOrCreateGate("ext-hangs").enable(1L);
        dispatcher.dispatchSlash(slashRequest("hangs", clock.now.get(), responder));

        assertTrue(timedOut.await(5L, TimeUnit.SECONDS),
                "the handler timeout must fire");
        assertTrue(!handlerFailed.get(), "a timeout is not a handler exception");

        dispatcher.detachAndCancelStragglers();
        executor.shutdownNow();
        scheduler.shutdownNow();
        never.complete(null);
    }

    @Test
    @DisplayName("repeated shutdown detaches stragglers safely and cancels outstanding work")
    void detachAndCancelStragglersIsSafeRepeatedly() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        FakeClock clock = new FakeClock();

        CompletableFuture<Void> never = new CompletableFuture<>();
        CommandRouter router = routerFor("strag", "ext-strag", ctx -> never);
        InteractionDispatcher dispatcher = newDispatcher(router, executor, scheduler, clock);
        dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {});

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), clock.now.get(), clock);
        dispatcher.getOrCreateGate("ext-strag").enable(1L);
        dispatcher.dispatchSlash(slashRequest("strag", clock.now.get(), responder));

        int first = dispatcher.detachAndCancelStragglers();
        int second = dispatcher.detachAndCancelStragglers();
        assertTrue(first >= 0 && second >= 0, "repeated detach must be safe");
        assertTrue(second == 0, "a second detach reports nothing new");

        executor.shutdownNow();
        scheduler.shutdownNow();
        never.complete(null);
    }

    // ------------------------------------------------------------------
    // Component dispatch parity
    // ------------------------------------------------------------------

    @Test
    @DisplayName("component safety defer never issues a second initial ACK")
    void componentSafetyDeferDoesNotDoubleAck() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + 100L);
        AckAssurance assurance = new AckAssurance();

        assertSame(AckAssurance.Outcome.ACKNOWLEDGED_BY_CORE,
                assurance.trySafetyDefer(responder, "button", "ext-b"));
        assertSame(AckAssurance.Outcome.ALREADY_ACKNOWLEDGED,
                assurance.trySafetyDefer(responder, "button", "ext-b"));
        assertEquals(1, transport.deferReplyCount.get());
    }

    // ------------------------------------------------------------------
    // Fake transport
    // ------------------------------------------------------------------

    private static final class FakeTransport implements InteractionTransport {
        final AtomicInteger deferReplyCount = new AtomicInteger(0);
        final AtomicInteger initialReplyCount = new AtomicInteger(0);
        final AtomicInteger editCount = new AtomicInteger(0);
        final AtomicReference<AcknowledgementState> lastAckState =
                new AtomicReference<>(AcknowledgementState.PENDING);
        volatile InteractionTransport.TransportResult initialResult =
                InteractionTransport.TransportResult.success();

        @Override public void bindExtensionId(String extensionId) {}

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendInitialReply(
                CommandReply reply, ResponseVisibility visibility) {
            initialReplyCount.incrementAndGet();
            lastAckState.set(AcknowledgementState.REPLIED);
            return CompletableFuture.completedFuture(initialResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendDeferReply(
                ResponseVisibility visibility) {
            deferReplyCount.incrementAndGet();
            lastAckState.set(visibility == ResponseVisibility.EPHEMERAL
                    ? AcknowledgementState.DEFERRED_EPHEMERAL : AcknowledgementState.DEFERRED_PUBLIC);
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendEditOriginal(
                CommandReply reply) {
            editCount.incrementAndGet();
            lastAckState.set(AcknowledgementState.REPLIED);
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendDeleteOriginal() {
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendFollowup(
                CommandReply reply, ResponseVisibility visibility) {
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendAutocompleteChoices(
                List<com.minebridge.api.command.CommandChoice> choices) {
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }
    }
}