package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.AutocompleteContext;
import com.minebridge.api.command.AutocompleteHandler;
import com.minebridge.api.command.AutocompleteResponder;
import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.CommandOptionValue;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordGuild;
import com.minebridge.api.command.DiscordLocale;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.FocusedOptionValue;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandHandler;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.command.SubcommandGroupDefinition;
import com.minebridge.api.command.TokenState;
import com.minebridge.core.command.sync.ScopeKey;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandRoutingAndDispatchTest {

    @Test
    void routesTopLevelSubcommandsGroupsAndAutocompleteAcrossScopes() {
        SlashCommandHandler topHandler = ctx -> CompletableFuture.completedFuture(null);
        SlashCommandHandler subHandler = ctx -> CompletableFuture.completedFuture(null);
        SlashCommandHandler groupSubHandler = ctx -> CompletableFuture.completedFuture(null);
        AutocompleteHandler acHandler = ctx -> CompletableFuture.completedFuture(null);

        SlashCommandDefinition globalTop = SlashCommandDefinition.builder()
                .name("ping")
                .description("Global ping")
                .scope(CommandScope.global())
                .options(List.of(CommandOption.builder()
                        .type(CommandOptionType.STRING)
                        .name("target")
                        .description("Target")
                        .autocomplete(true)
                        .autocompleteHandler(acHandler)
                        .build()))
                .handler(topHandler)
                .build();

        SlashCommandDefinition guildAdmin = SlashCommandDefinition.builder()
                .name("admin")
                .description("Guild admin")
                .scope(CommandScope.guild(500L))
                .subcommands(List.of(SubcommandDefinition.builder()
                        .name("status")
                        .description("Status")
                        .handler(subHandler)
                        .build()))
                .subcommandGroups(List.of(SubcommandGroupDefinition.builder()
                        .name("user")
                        .description("User group")
                        .subcommands(List.of(SubcommandDefinition.builder()
                                .name("ban")
                                .description("Ban")
                                .options(List.of(CommandOption.builder()
                                        .type(CommandOptionType.STRING)
                                        .name("reason")
                                        .description("Reason")
                                        .autocomplete(true)
                                        .autocompleteHandler(acHandler)
                                        .build()))
                                .handler(groupSubHandler)
                                .build()))
                        .build()))
                .build();

        CommandRouter router = new CommandRouter();
        router.publishSnapshot(Map.of(
                ScopeKey.global(), Map.of("ping", CommandRouter.RoutedCommand.from("ext-a", 1L, globalTop)),
                ScopeKey.guild(500L), Map.of("admin", CommandRouter.RoutedCommand.from("ext-a", 1L, guildAdmin))));

        assertSame(topHandler, router.resolveSlash(ScopeKey.global(), "ping", null, null).orElseThrow().handler());
        assertTrue(router.resolveSlash(ScopeKey.guild(500L), "ping", null, null).isEmpty());
        assertSame(subHandler, router.resolveSlash(ScopeKey.guild(500L), "admin", null, "status").orElseThrow().handler());
        assertSame(groupSubHandler, router.resolveSlash(ScopeKey.guild(500L), "admin", "user", "ban").orElseThrow().handler());
        assertSame(acHandler, router.resolveAutocomplete(ScopeKey.global(), "ping", null, null, "target").orElseThrow().handler());
        assertSame(acHandler, router.resolveAutocomplete(ScopeKey.guild(500L), "admin", "user", "ban", "reason").orElseThrow().handler());
        assertTrue(router.resolveAutocomplete(ScopeKey.guild(500L), "admin", "user", "ban", "missing").isEmpty());
    }

    @Test
    void deduplicatorEnforcesStrictCapacityExpiryReplacementAndConcurrency() throws Exception {
        AtomicLong clock = new AtomicLong(1_000L);
        InteractionDeduplicator dedup = new InteractionDeduplicator(2, 100L, clock::get);

        assertEquals(InteractionDeduplicator.AcquireOutcome.ADMITTED, dedup.tryAcquire(1L));
        assertEquals(InteractionDeduplicator.AcquireOutcome.DUPLICATE, dedup.tryAcquire(1L));
        assertEquals(InteractionDeduplicator.AcquireOutcome.ADMITTED, dedup.tryAcquire(2L));
        assertEquals(2, dedup.getActiveCount());

        // Capacity exhausted -> fail-closed
        assertEquals(InteractionDeduplicator.AcquireOutcome.CAPACITY_EXHAUSTED, dedup.tryAcquire(3L));

        // Advance clock past TTL: replacing expired id 1 reuses slot; id 3 evicts expired id 2
        clock.addAndGet(150L);
        assertEquals(InteractionDeduplicator.AcquireOutcome.ADMITTED, dedup.tryAcquire(1L));
        assertEquals(InteractionDeduplicator.AcquireOutcome.ADMITTED, dedup.tryAcquire(3L));
        assertTrue(dedup.getActiveCount() <= 2);

        // Concurrent insertion stress test never exceeds maxCapacity
        InteractionDeduplicator concurrent = new InteractionDeduplicator(50, 60_000_000_000L, System::nanoTime);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger admittedCount = new AtomicInteger();
        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            int offset = t * 100;
            tasks.add(CompletableFuture.runAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException ignored) {
                }
                for (int i = 0; i < 25; i++) {
                    if (concurrent.tryAcquire(offset + i) == InteractionDeduplicator.AcquireOutcome.ADMITTED) {
                        admittedCount.incrementAndGet();
                    }
                }
            }, pool));
        }
        start.countDown();
        CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).join();
        pool.shutdownNow();

        assertEquals(50, admittedCount.get());
        assertEquals(50, concurrent.getActiveCount());
    }

    @Test
    void dispatchGateSeparatesSlashAndAutocompleteLimitsAndReleasesPermitOnce() {
        ExtensionDispatchGate gate = new ExtensionDispatchGate("ext-a", 1, 1);
        gate.enable(2L);

        // Stale generation rejected as UNAVAILABLE
        ExtensionDispatchGate.AdmissionResult stale = gate.tryAdmit(false, 1L);
        assertFalse(stale.admitted());
        assertEquals(ExtensionDispatchGate.RejectionReason.UNAVAILABLE, stale.rejectionReason());

        // 1 slash admitted; 2nd slash BUSY; 1 autocomplete still ADMITTED independently!
        ExtensionDispatchGate.AdmissionResult slash1 = gate.tryAdmit(false, 2L);
        assertTrue(slash1.admitted());
        assertEquals(ExtensionDispatchGate.RejectionReason.BUSY, gate.tryAdmit(false, 2L).rejectionReason());

        ExtensionDispatchGate.AdmissionResult ac1 = gate.tryAdmit(true, 2L);
        assertTrue(ac1.admitted());
        assertEquals(1, gate.getSlashInFlight());
        assertEquals(1, gate.getAutocompleteInFlight());

        // Double release is idempotent
        slash1.permit().release();
        slash1.permit().release();
        assertEquals(0, gate.getSlashInFlight());
        assertEquals(1, gate.getAutocompleteInFlight());
        ac1.permit().release();
        assertEquals(0, gate.getAutocompleteInFlight());
    }

    @Test
    void responderEnforces10008ConfirmedVsUncertainAndProjectedQueueReconciliation() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, 1_000_000L, clock::get);

        // Defer -> sendFollowup blocked synchronously; editOriginal -> sendFollowup allowed
        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();
        assertEquals(AcknowledgementState.DEFERRED_EPHEMERAL, responder.getAcknowledgementState());
        assertThrows(IllegalStateException.class,
                () -> responder.sendFollowup(CommandReply.text("Followup"), ResponseVisibility.PUBLIC));

        // Hold edit 1, queue edit 2 -> edit 1 returns 10008 -> actual DELETED, edit 2 fails without dispatch!
        transport.holdNextEdit();
        CompletableFuture<Void> edit1 = responder.editOriginal(CommandReply.text("First")).toCompletableFuture();
        CompletableFuture<Void> edit2 = responder.editOriginal(CommandReply.text("Second")).toCompletableFuture();
        CompletableFuture<Void> followupAfter = responder.sendFollowup(
                CommandReply.text("After 10008"), ResponseVisibility.PUBLIC).toCompletableFuture();

        // edit -> delete -> third edit throws synchronously against projected DELETED
        transport.releaseHeldEdit(InteractionTransport.TransportResult.unknownMessage("10008", null));

        CompletionException e1 = assertThrows(CompletionException.class, edit1::join);
        assertEquals(InteractionFailureReason.DISCORD_API_ERROR,
                ((InteractionDeliveryException) e1.getCause()).getReason());
        assertEquals(AcknowledgementState.DELETED, responder.getAcknowledgementState());
        assertEquals(TokenState.ACTIVE, responder.getTokenState());

        // edit2 was invalidated before dispatch and failed with IllegalStateException
        CompletionException e2 = assertThrows(CompletionException.class, edit2::join);
        assertTrue(e2.getCause() instanceof IllegalStateException);
        assertEquals(1, transport.editCalls);

        // follow-up is legal in DELETED + ACTIVE and succeeded
        followupAfter.join();
        assertEquals(1, transport.followupCalls);

        // UNCERTAIN + 10008 stays UNCERTAIN + BEFORE_ACK
        FakeTransport uncertainTransport = new FakeTransport();
        uncertainTransport.nextInitialResult = InteractionTransport.TransportResult.ambiguousFailure("502", null);
        CoreInteractionResponder uncertainResponder =
                new CoreInteractionResponder(uncertainTransport, 1_000_000L, clock::get);
        assertThrows(CompletionException.class,
                () -> uncertainResponder.reply(CommandReply.text("Hi"), ResponseVisibility.PUBLIC).toCompletableFuture().join());
        assertEquals(AcknowledgementState.UNCERTAIN, uncertainResponder.getAcknowledgementState());
        assertEquals(TokenState.BEFORE_ACK, uncertainResponder.getTokenState());
        assertThrows(IllegalStateException.class,
                () -> uncertainResponder.sendFollowup(CommandReply.text("F"), ResponseVisibility.PUBLIC));

        uncertainTransport.nextEditResult = InteractionTransport.TransportResult.unknownMessage("10008", null);
        assertThrows(CompletionException.class,
                () -> uncertainResponder.editOriginal(CommandReply.text("Recover")).toCompletableFuture().join());
        assertEquals(AcknowledgementState.UNCERTAIN, uncertainResponder.getAcknowledgementState());
        assertEquals(TokenState.BEFORE_ACK, uncertainResponder.getTokenState());
    }

    @Test
    void dispatcherHoldsPermitDuringTimeoutUntilActualStageTerminatesAndHandlesRejection() throws Exception {
        ScheduledExecutorService timeoutExec = Executors.newSingleThreadScheduledExecutor();
        Executor rejectingSlashExec = command -> {
            throw new RejectedExecutionException("saturated");
        };
        ExecutorService normalExec = Executors.newCachedThreadPool();
        try {
            CommandRouter router = new CommandRouter();
            CompletableFuture<Void> slowStage = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return false; // Simulate a handler that ignores best-effort cancellation
                }
            };
            SlashCommandDefinition slowCmd = SlashCommandDefinition.builder()
                    .name("slow")
                    .description("Slow")
                    .handler(ctx -> slowStage)
                    .build();
            router.publishSnapshot(Map.of(
                    ScopeKey.global(), Map.of("slow", CommandRouter.RoutedCommand.from("ext-a", 1L, slowCmd))));

            // 1) Executor rejection releases permit and sends emergency busy reply
            InteractionDispatcher rejectingDispatcher = new InteractionDispatcher(
                    router,
                    new InteractionDeduplicator(),
                    rejectingSlashExec,
                    normalExec,
                    timeoutExec,
                    50_000_000L,
                    System::nanoTime);
            ExtensionDispatchGate gate1 = rejectingDispatcher.getOrCreateGate("ext-a");
            gate1.enable(1L);

            RecordingEmergency emergency = new RecordingEmergency();
            FakeTransport transport1 = new FakeTransport();
            rejectingDispatcher.dispatchSlash(createSlashRequest(101L, "slow", transport1, emergency));
            assertEquals(1, emergency.busyCount);
            assertEquals(0, gate1.getSlashInFlight());

            // 2) Timeout fires while slowStage is still running -> fallback sent, permit STILL held until slowStage completes!
            CountDownLatch timeoutObserved = new CountDownLatch(1);
            CountDownLatch handlerTaskFinished = new CountDownLatch(1);
            Executor latchExec = command -> normalExec.execute(() -> {
                try {
                    command.run();
                } finally {
                    handlerTaskFinished.countDown();
                }
            });
            InteractionDispatcher timeoutDispatcher = new InteractionDispatcher(
                    router,
                    new InteractionDeduplicator(),
                    latchExec,
                    latchExec,
                    timeoutExec,
                    40_000_000L,
                    System::nanoTime);
            timeoutDispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
                @Override
                public void onHandlerTimeout(String extensionId, boolean autocomplete, long durationNanos) {
                    timeoutObserved.countDown();
                }
            });
            ExtensionDispatchGate gate2 = timeoutDispatcher.getOrCreateGate("ext-a");
            gate2.enable(1L);

            FakeTransport transport2 = new FakeTransport();
            timeoutDispatcher.dispatchSlash(createSlashRequest(102L, "slow", transport2, new RecordingEmergency()));

            assertTrue(timeoutObserved.await(2, TimeUnit.SECONDS));
            assertTrue(handlerTaskFinished.await(2, TimeUnit.SECONDS));
            assertEquals(1, gate2.getSlashInFlight()); // Permit NOT released on timeout!
            assertEquals(1, transport2.initialReplyCalls); // Ephemeral timeout fallback sent

            slowStage.complete(null);
            assertTrue(gate2.awaitDrain(TimeUnit.SECONDS.toNanos(2)));
            assertEquals(0, gate2.getSlashInFlight());
        } finally {
            timeoutExec.shutdownNow();
            normalExec.shutdownNow();
        }
    }

    @Test
    void mapsOutOfRangeIntegerAutocompleteSafelyWithoutThrowing() {
        Optional<FocusedOptionValue> maxSafe = InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, "9007199254740991");
        assertTrue(maxSafe.isPresent());
        assertEquals(9_007_199_254_740_991L,
                ((FocusedOptionValue.IntegerFocusedValue) maxSafe.get()).value());

        Optional<FocusedOptionValue> minSafe = InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, "-9007199254740991");
        assertTrue(minSafe.isPresent());
        assertEquals(-9_007_199_254_740_991L,
                ((FocusedOptionValue.IntegerFocusedValue) minSafe.get()).value());

        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, "9007199254740992").isEmpty());
        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, "-9007199254740992").isEmpty());
        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, Long.toString(Long.MAX_VALUE)).isEmpty());
        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, Long.toString(Long.MIN_VALUE)).isEmpty());
        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, "not-a-number").isEmpty());
        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.NUMBER, "NaN").isEmpty());
        assertTrue(InteractionContextMapper.tryMapFocusedOption(
                "amount", OptionType.INTEGER, "").isPresent());
    }

    @Test
    void enforcesAutocompleteAbsoluteDeadlineWith500MsSafetyMarginFromReceivedNanos() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        long receivedNanos = clock.get();
        long expectedDeadlineNanos = receivedNanos
                + (InteractionDispatcher.SLASH_ACK_DEADLINE_NANOS
                - InteractionDispatcher.AUTOCOMPLETE_SAFETY_MARGIN_NANOS);
        assertEquals(receivedNanos + 2_500_000_000L, expectedDeadlineNanos);

        CommandRouter router = new CommandRouter();
        AtomicInteger handlerCalls = new AtomicInteger();
        AutocompleteHandler acHandler = ctx -> {
            handlerCalls.incrementAndGet();
            return ctx.getResponder().respond(List.of(CommandChoice.ofString("One", "1")));
        };
        SlashCommandDefinition cmd = SlashCommandDefinition.builder()
                .name("give")
                .description("Give")
                .options(List.of(CommandOption.builder()
                        .type(CommandOptionType.STRING)
                        .name("item")
                        .description("Item")
                        .autocomplete(true)
                        .autocompleteHandler(acHandler)
                        .build()))
                .handler(ctx -> CompletableFuture.completedFuture(null))
                .build();
        router.publishSnapshot(Map.of(
                ScopeKey.global(), Map.of("give", CommandRouter.RoutedCommand.from("ext-a", 1L, cmd))));

        ScheduledExecutorService timeoutExec = Executors.newSingleThreadScheduledExecutor();
        try {
            InteractionDispatcher dispatcher = new InteractionDispatcher(
                    router,
                    new InteractionDeduplicator(),
                    Runnable::run,
                    Runnable::run,
                    timeoutExec,
                    InteractionDispatcher.DEFAULT_SLASH_TIMEOUT_NANOS,
                    clock::get);
            ExtensionDispatchGate gate = dispatcher.getOrCreateGate("ext-a");
            gate.enable(1L);

            // 1ns before the 2.5s safety-margin deadline -> admitted and responds
            clock.set(receivedNanos + 2_499_999_999L);
            FakeTransport okTransport = new FakeTransport();
            RecordingEmergency okEmergency = new RecordingEmergency();
            dispatcher.dispatchAutocomplete(createAutocompleteRequest(
                    501L, receivedNanos, expectedDeadlineNanos, clock, okTransport, okEmergency));
            assertEquals(1, handlerCalls.get());
            assertEquals(0, okEmergency.emptyAutocompleteCount);

            // At exact 2.5s safety-margin deadline -> rejected before handler runs and responder refuses late send
            clock.set(receivedNanos + 2_500_000_000L);
            FakeTransport lateTransport = new FakeTransport();
            RecordingEmergency lateEmergency = new RecordingEmergency();
            InteractionDispatcher.AutocompleteRequest lateReq = createAutocompleteRequest(
                    502L, receivedNanos, expectedDeadlineNanos, clock, lateTransport, lateEmergency);
            assertEquals(AckDeadlineState.DEADLINE_ELAPSED, lateReq.context().getResponder().getAckDeadlineState());
            assertThrows(IllegalStateException.class,
                    () -> lateReq.context().getResponder().respond(List.of()));
            dispatcher.dispatchAutocomplete(lateReq);
            assertEquals(1, handlerCalls.get());
            assertEquals(0, lateEmergency.emptyAutocompleteCount);
        } finally {
            timeoutExec.shutdownNow();
        }
    }

    @Test
    void detachAndCancelStragglersCancelsFuturesDetachesObservationAndAllowsLatePermitRelease() throws Exception {
        ScheduledExecutorService timeoutExec = Executors.newSingleThreadScheduledExecutor();
        ExecutorService normalExec = Executors.newCachedThreadPool();
        try {
            CommandRouter router = new CommandRouter();
            AtomicBoolean cancelled = new AtomicBoolean(false);
            CountDownLatch slowStarted = new CountDownLatch(1);
            CompletableFuture<Void> slowStage = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    cancelled.set(true);
                    return false; // Simulate handler ignoring cancellation until later completion
                }
            };
            SlashCommandDefinition fastCmd = SlashCommandDefinition.builder()
                    .name("fast")
                    .description("Fast")
                    .handler(ctx -> ctx.getResponder().reply(
                            CommandReply.text("fast-ok"), ResponseVisibility.PUBLIC).thenApply(v -> null))
                    .build();
            SlashCommandDefinition slowCmd = SlashCommandDefinition.builder()
                    .name("slow")
                    .description("Slow")
                    .handler(ctx -> {
                        slowStarted.countDown();
                        return slowStage;
                    })
                    .build();
            router.publishSnapshot(Map.of(
                    ScopeKey.global(), Map.of(
                            "fast", CommandRouter.RoutedCommand.from("ext-a", 1L, fastCmd),
                            "slow", CommandRouter.RoutedCommand.from("ext-a", 1L, slowCmd))));

            AtomicInteger successCount = new AtomicInteger();
            AtomicInteger failureCount = new AtomicInteger();
            AtomicInteger timeoutCount = new AtomicInteger();
            CountDownLatch fastDone = new CountDownLatch(1);
            CountDownLatch slowTaskReturned = new CountDownLatch(2);
            Executor slowLatchExec = task -> normalExec.execute(() -> {
                try {
                    task.run();
                } finally {
                    slowTaskReturned.countDown();
                }
            });
            InteractionDispatcher dispatcher = new InteractionDispatcher(
                    router,
                    new InteractionDeduplicator(),
                    slowLatchExec,
                    normalExec,
                    timeoutExec,
                    10_000_000_000L,
                    System::nanoTime);
            dispatcher.setObserver(new InteractionDispatcher.DispatchObserver() {
                @Override public void onHandlerSuccess(String extId, boolean ac, long d) {
                    successCount.incrementAndGet();
                    fastDone.countDown();
                }
                @Override public void onHandlerFailure(String extId, boolean ac, Throwable e, long d) {
                    failureCount.incrementAndGet();
                }
                @Override public void onHandlerTimeout(String extId, boolean ac, long d) {
                    timeoutCount.incrementAndGet();
                }
            });
            ExtensionDispatchGate gate = dispatcher.getOrCreateGate("ext-a");
            gate.enable(1L);

            // Normal completed handler is unaffected
            FakeTransport fastTransport = new FakeTransport();
            dispatcher.dispatchSlash(createSlashRequest(801L, "fast", fastTransport, new RecordingEmergency()));
            assertTrue(fastDone.await(2, TimeUnit.SECONDS));
            assertEquals(1, successCount.get());
            assertEquals(1, fastTransport.initialReplyCalls);

            // Start straggler, then detach in Step 5
            FakeTransport slowTransport = new FakeTransport();
            dispatcher.dispatchSlash(createSlashRequest(802L, "slow", slowTransport, new RecordingEmergency()));
            assertTrue(slowStarted.await(2, TimeUnit.SECONDS));
            assertTrue(slowTaskReturned.await(2, TimeUnit.SECONDS));

            int detached = dispatcher.detachAndCancelStragglers();
            assertEquals(1, detached);
            assertTrue(cancelled.get());
            assertEquals(1, gate.getSlashInFlight());

            // Late completion after detachment must NOT trigger fallback reply or observer callbacks,
            // and MUST safely release the permit.
            slowStage.complete(null);
            assertTrue(gate.awaitDrain(TimeUnit.SECONDS.toNanos(2)));
            assertEquals(0, gate.getSlashInFlight());
            assertEquals(0, slowTransport.initialReplyCalls);
            assertEquals(1, successCount.get());
            assertEquals(0, failureCount.get());
            assertEquals(0, timeoutCount.get());
        } finally {
            timeoutExec.shutdownNow();
            normalExec.shutdownNow();
        }
    }

    @Test
    void detachAndCancelStragglersHandlesRuntimeExceptionsFromStageCancellationSafely() throws Exception {
        ScheduledExecutorService timeoutExec = Executors.newSingleThreadScheduledExecutor();
        ExecutorService normalExec = Executors.newCachedThreadPool();
        try {
            CommandRouter router = new CommandRouter();
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch taskReturned = new CountDownLatch(1);
            CompletableFuture<Void> throwingCancelStage = new CompletableFuture<>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    throw new IllegalStateException("cancel blew up");
                }
            };
            SlashCommandDefinition cmd = SlashCommandDefinition.builder()
                    .name("throwcancel")
                    .description("Throw on cancel")
                    .handler(ctx -> {
                        started.countDown();
                        return throwingCancelStage;
                    })
                    .build();
            router.publishSnapshot(Map.of(
                    ScopeKey.global(), Map.of("throwcancel", CommandRouter.RoutedCommand.from("ext-a", 1L, cmd))));

            Executor latchExec = task -> normalExec.execute(() -> {
                try {
                    task.run();
                } finally {
                    taskReturned.countDown();
                }
            });
            InteractionDispatcher dispatcher = new InteractionDispatcher(
                    router,
                    new InteractionDeduplicator(),
                    latchExec,
                    normalExec,
                    timeoutExec,
                    10_000_000_000L,
                    System::nanoTime);
            ExtensionDispatchGate gate = dispatcher.getOrCreateGate("ext-a");
            gate.enable(1L);

            FakeTransport transport = new FakeTransport();
            dispatcher.dispatchSlash(createSlashRequest(901L, "throwcancel", transport, new RecordingEmergency()));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            assertTrue(taskReturned.await(2, TimeUnit.SECONDS));

            // Must not throw even when stage.cancel() throws IllegalStateException
            assertEquals(1, dispatcher.detachAndCancelStragglers());
            throwingCancelStage.complete(null);
            assertTrue(gate.awaitDrain(TimeUnit.SECONDS.toNanos(2)));
            assertEquals(0, gate.getSlashInFlight());
            assertEquals(0, transport.initialReplyCalls);
        } finally {
            timeoutExec.shutdownNow();
            normalExec.shutdownNow();
        }
    }

    @Test
    void throwingDeliveryFailureObserverDoesNotCorruptResponderStateOrPostAckQueueDrain() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, 1_000L, () -> 2_000L);
        responder.setDeliveryFailureObserver(reason -> {
            throw new IllegalStateException("observer failure");
        });

        // Initial defer succeeds
        responder.deferReply(ResponseVisibility.PUBLIC).toCompletableFuture().join();
        assertEquals(AcknowledgementState.DEFERRED_PUBLIC, responder.getAcknowledgementState());

        // First edit fails -> observer throws -> caught safely, stage still completes with InteractionDeliveryException
        transport.holdNextEdit();
        CompletableFuture<Void> edit1 = responder.editOriginal(CommandReply.text("fail")).toCompletableFuture();
        CompletableFuture<Void> edit2 = responder.editOriginal(CommandReply.text("recover")).toCompletableFuture();
        transport.releaseHeldEdit(InteractionTransport.TransportResult.ambiguousFailure("502", null));

        CompletionException ex = assertThrows(CompletionException.class, edit1::join);
        assertTrue(ex.getCause() instanceof InteractionDeliveryException);
        // Second queued edit still drained and succeeded!
        edit2.join();
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());

        // Autocomplete responder with throwing observer still completes cleanly with InteractionDeliveryException
        FakeTransport acTransport = new FakeTransport();
        acTransport.nextAutocompleteResult = InteractionTransport.TransportResult.definitiveError("400", null);
        CoreAutocompleteResponder acResponder = new CoreAutocompleteResponder(
                acTransport, CommandOptionType.STRING, 10_000L, () -> 1_000L);
        acResponder.setDeliveryFailureObserver(reason -> {
            throw new IllegalStateException("ac observer failure");
        });
        CompletionException acEx = assertThrows(CompletionException.class,
                () -> acResponder.respond(List.of()).toCompletableFuture().join());
        assertTrue(acEx.getCause() instanceof InteractionDeliveryException);
        assertEquals(AcknowledgementState.PENDING, acResponder.getAcknowledgementState());
    }

    private static InteractionDispatcher.AutocompleteRequest createAutocompleteRequest(
            long id,
            long receivedNanos,
            long ackDeadlineNanos,
            AtomicLong clock,
            InteractionTransport transport,
            InteractionDispatcher.EmergencyResponder emergency) {
        CoreAutocompleteResponder responder = new CoreAutocompleteResponder(
                transport, CommandOptionType.STRING, ackDeadlineNanos, clock::get);
        DiscordUser user = new DiscordUser(1L, "steve", Optional.empty(), false);
        AutocompleteContext ctx = new AutocompleteContext() {
            @Override public long getInteractionId() { return id; }
            @Override public String getCommandName() { return "give"; }
            @Override public Optional<String> getSubcommandGroup() { return Optional.empty(); }
            @Override public Optional<String> getSubcommandName() { return Optional.empty(); }
            @Override public CommandScope getScope() { return CommandScope.global(); }
            @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
            @Override public InteractionActor getActor() { return new InteractionActor(user, Optional.empty()); }
            @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordChannel> getChannel() { return Optional.empty(); }
            @Override public String getInteractionLocaleTag() { return "en-US"; }
            @Override public Optional<DiscordLocale> getInteractionLocale() { return Optional.of(DiscordLocale.ENGLISH_US); }
            @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
            @Override public Optional<DiscordLocale> getGuildLocale() { return Optional.empty(); }
            @Override public Instant getCreatedAt() { return Instant.EPOCH; }
            @Override public AutocompleteResponder getResponder() { return responder; }
            @Override public FocusedOptionValue getFocusedOption() {
                return new FocusedOptionValue.StringFocusedValue("item", "di");
            }
            @Override public Map<String, CommandOptionValue> getEnteredOptions() { return Map.of(); }
        };
        return new InteractionDispatcher.AutocompleteRequest() {
            @Override public long interactionId() { return id; }
            @Override public ScopeKey scopeKey() { return ScopeKey.global(); }
            @Override public String commandName() { return "give"; }
            @Override public String subcommandGroup() { return null; }
            @Override public String subcommandName() { return null; }
            @Override public String focusedOptionName() { return "item"; }
            @Override public long receivedNanos() { return receivedNanos; }
            @Override public AutocompleteContext context() { return ctx; }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() { return emergency; }
        };
    }

    private static InteractionDispatcher.SlashRequest createSlashRequest(
            long id,
            String name,
            InteractionTransport transport,
            InteractionDispatcher.EmergencyResponder emergency) {
        long now = System.nanoTime();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, now, System::nanoTime);
        DiscordUser user = new DiscordUser(1L, "steve", Optional.empty(), false);
        SlashCommandContext ctx = new SlashCommandContext() {
            @Override public long getInteractionId() { return id; }
            @Override public String getCommandName() { return name; }
            @Override public Optional<String> getSubcommandGroup() { return Optional.empty(); }
            @Override public Optional<String> getSubcommandName() { return Optional.empty(); }
            @Override public CommandScope getScope() { return CommandScope.global(); }
            @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
            @Override public InteractionActor getActor() { return new InteractionActor(user, Optional.empty()); }
            @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordChannel> getChannel() { return Optional.empty(); }
            @Override public String getInteractionLocaleTag() { return "en-US"; }
            @Override public Optional<DiscordLocale> getInteractionLocale() { return Optional.of(DiscordLocale.ENGLISH_US); }
            @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
            @Override public Optional<DiscordLocale> getGuildLocale() { return Optional.empty(); }
            @Override public Instant getCreatedAt() { return Instant.EPOCH; }
            @Override public InteractionResponder getResponder() { return responder; }
            @Override public Map<String, CommandOptionValue> getOptions() { return Map.of(); }
        };
        return new InteractionDispatcher.SlashRequest() {
            @Override public long interactionId() { return id; }
            @Override public ScopeKey scopeKey() { return ScopeKey.global(); }
            @Override public String commandName() { return name; }
            @Override public String subcommandGroup() { return null; }
            @Override public String subcommandName() { return null; }
            @Override public long receivedNanos() { return now; }
            @Override public SlashCommandContext context() { return ctx; }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() { return emergency; }
        };
    }

    private static final class RecordingEmergency implements InteractionDispatcher.EmergencyResponder {
        int unavailableCount;
        int busyCount;
        int emptyAutocompleteCount;

        @Override public void sendUnavailable() { unavailableCount++; }
        @Override public void sendBusy() { busyCount++; }
        @Override public void sendEmptyAutocomplete() { emptyAutocompleteCount++; }
    }

    private static final class FakeTransport implements InteractionTransport {
        int initialReplyCalls;
        int editCalls;
        int followupCalls;
        TransportResult nextInitialResult = TransportResult.success();
        TransportResult nextEditResult = TransportResult.success();
        TransportResult nextAutocompleteResult = TransportResult.success();
        private CompletableFuture<TransportResult> heldEdit;

        void holdNextEdit() {
            heldEdit = new CompletableFuture<>();
        }

        void releaseHeldEdit(TransportResult result) {
            if (heldEdit != null) {
                CompletableFuture<TransportResult> target = heldEdit;
                heldEdit = null;
                target.complete(result);
            }
        }

        @Override
        public CompletableFuture<TransportResult> sendInitialReply(CommandReply reply, ResponseVisibility visibility) {
            initialReplyCalls++;
            return CompletableFuture.completedFuture(nextInitialResult);
        }

        @Override
        public CompletableFuture<TransportResult> sendDeferReply(ResponseVisibility visibility) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }

        @Override
        public CompletableFuture<TransportResult> sendEditOriginal(CommandReply reply) {
            editCalls++;
            if (heldEdit != null) {
                return heldEdit;
            }
            return CompletableFuture.completedFuture(nextEditResult);
        }

        @Override
        public CompletableFuture<TransportResult> sendDeleteOriginal() {
            return CompletableFuture.completedFuture(TransportResult.success());
        }

        @Override
        public CompletableFuture<TransportResult> sendFollowup(CommandReply reply, ResponseVisibility visibility) {
            followupCalls++;
            return CompletableFuture.completedFuture(TransportResult.success());
        }

        @Override
        public CompletableFuture<TransportResult> sendAutocompleteChoices(List<CommandChoice> choices) {
            return CompletableFuture.completedFuture(nextAutocompleteResult);
        }
    }
}
