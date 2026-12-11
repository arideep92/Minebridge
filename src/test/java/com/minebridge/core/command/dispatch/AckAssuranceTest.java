package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.ResponseVisibility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AckAssuranceTest {

    private static final long T0 = 1_000L;

    @Test
    @DisplayName("dispatcher safety defers an unacknowledged slash interaction before Discord's deadline")
    void dispatcherDefersUnacknowledgedSlashInteraction() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + 100L);

        AckAssurance assurance = new AckAssurance();
        AckAssurance.Outcome outcome = assurance.trySafetyDefer(responder, "slowcmd", "ext-a");

        assertSame(
                AckAssurance.Outcome.ACKNOWLEDGED_BY_CORE, outcome,
                "Core should have deferred the unacknowledged interaction");
        assertEquals(AcknowledgementState.DEFERRED_EPHEMERAL, responder.getAcknowledgementState());
        assertEquals(1, transport.deferReplyCalls);
    }

    @Test
    @DisplayName("safety defer is a no-op once the handler has already acknowledged")
    void safetyDeferIsNoOpWhenAlreadyAcknowledged() {
        CoreInteractionResponder responder = new CoreInteractionResponder(
                new FakeTransport(), T0, () -> T0 + 100L);
        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();

        AckAssurance assurance = new AckAssurance();
        AckAssurance.Outcome outcome = assurance.trySafetyDefer(responder, "fastcmd", "ext-a");

        assertSame(AckAssurance.Outcome.ALREADY_ACKNOWLEDGED, outcome,
                "Core must not re-acknowledge an acknowledged interaction");
        assertEquals(AcknowledgementState.DEFERRED_EPHEMERAL, responder.getAcknowledgementState());
    }

    @Test
    @DisplayName("repeated safety defer never produces a second initial ACK")
    void repeatedSafetyDeferDoesNotDoubleAck() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + 100L);
        AckAssurance assurance = new AckAssurance();

        assertSame(AckAssurance.Outcome.ACKNOWLEDGED_BY_CORE,
                assurance.trySafetyDefer(responder, "button", "ext-b"));
        assertSame(AckAssurance.Outcome.ALREADY_ACKNOWLEDGED,
                assurance.trySafetyDefer(responder, "button", "ext-b"));
        assertSame(AckAssurance.Outcome.ALREADY_ACKNOWLEDGED,
                assurance.trySafetyDefer(responder, "button", "ext-b"));
        assertEquals(1, transport.deferReplyCalls);
    }

    @Test
    @DisplayName("safety defer takes no action after Discord's deadline has elapsed")
    void safetyDeferIsNoOpAfterDeadline() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + CoreInteractionResponder.INITIAL_ACK_DEADLINE_NANOS + 1L);

        AckAssurance assurance = new AckAssurance();
        AckAssurance.Outcome outcome = assurance.trySafetyDefer(responder, "toolate", "ext-c");

        assertSame(AckAssurance.Outcome.DEADLINE_ELAPSED, outcome,
                "the token is already invalid at Discord");
        assertEquals(0, transport.deferReplyCalls);
    }

    @Test
    @DisplayName("safety defer takes no action once Discord has expired the interaction")
    void safetyDeferIsNoOpWhenDiscordExpired() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + 100L);
        CompletableFuture<InteractionTransport.TransportResult> deferred =
                new CompletableFuture<>();
        transport.deferReplyFuture = deferred;
        responder.deferReply(ResponseVisibility.EPHEMERAL);

        AckAssurance assurance = new AckAssurance();
        assertSame(AckAssurance.Outcome.ALREADY_ACKNOWLEDGED,
                assurance.trySafetyDefer(responder, "expired", "ext-d"));

        deferred.complete(InteractionTransport.TransportResult.unknownInteraction("10062", null));
        // 10062 is terminal: the token is dead and the state never reopens.
        assertSame(AckAssurance.Outcome.ALREADY_ACKNOWLEDGED,
                assurance.trySafetyDefer(responder, "expired", "ext-d"));
        assertEquals(1, transport.deferReplyCalls);
    }

    @Test
    @DisplayName("concurrent safety defer and handler ACK dispatch exactly one initial ACK")
    void concurrentSafetyDeferAndHandlerAckDispatchExactlyOnce() throws Exception {
        for (int round = 0; round < 32; round++) {
            FakeTransport transport = new FakeTransport();
            CoreInteractionResponder responder = new CoreInteractionResponder(
                    transport, T0, () -> T0 + 100L);
            AckAssurance assurance = new AckAssurance();

            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(6);
            ExecutorService pool = Executors.newFixedThreadPool(6);
            for (int i = 0; i < 6; i++) {
                final boolean assurancePath = (i % 2 == 0);
                pool.execute(() -> {
                    try {
                        start.await();
                        if (assurancePath) {
                            assurance.trySafetyDefer(responder, "racy", "ext-r");
                        } else {
                            responder.deferReply(ResponseVisibility.PUBLIC)
                                    .toCompletableFuture().join();
                        }
                    } catch (RuntimeException | InterruptedException ex) {
                        if (ex instanceof InterruptedException) {
                            Thread.currentThread().interrupt();
                        }
                        // Expected: exactly one claim loses.
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(10L, TimeUnit.SECONDS));
            pool.shutdown();
            assertTrue(pool.awaitTermination(10L, TimeUnit.SECONDS));

            assertEquals(1, transport.deferReplyCalls,
                    "at most one initial ACK dispatch is permitted (round " + round + ")");
            assertTrue(
                    responder.getAcknowledgementState() == AcknowledgementState.DEFERRED_EPHEMERAL
                    || responder.getAcknowledgementState() == AcknowledgementState.DEFERRED_PUBLIC,
                    "round " + round + " left state " + responder.getAcknowledgementState());
        }
    }

    @Test
    @DisplayName("an in-flight initial ACK cannot be re-acknowledged by a fallback")
    void inFlightInitialAckCannotBeReAcknowledged() {
        FakeTransport transport = new FakeTransport();
        CompletableFuture<InteractionTransport.TransportResult> pending =
                new CompletableFuture<>();
        transport.deferReplyFuture = pending;
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, T0, () -> T0 + 100L);

        responder.deferReply(ResponseVisibility.EPHEMERAL);

        // The second attempt fails synchronously: the responder rejects it before dispatch.
        IllegalStateException rejected = assertThrows(
                IllegalStateException.class,
                () -> responder.reply(CommandReply.text("second"), ResponseVisibility.PUBLIC));
        assertTrue(rejected.getMessage().contains("already attempted"));
        assertEquals(0, transport.initialReplyCalls);
        assertEquals(1, transport.deferReplyCalls);

        pending.complete(InteractionTransport.TransportResult.success());
    }

    @Test
    @DisplayName("autocomplete responder answers exactly once while PENDING")
    void autocompleteResponderAcceptsOnceWhilePending() {
        CoreAutocompleteResponder responder = coreAutocompleteResponder(
                T0 + InteractionDispatcher.SLASH_ACK_DEADLINE_NANOS, () -> T0 + 100L,
                new FakeTransport());

        responder.respond(List.of()).toCompletableFuture().join();
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());

        IllegalStateException second = assertThrows(
                IllegalStateException.class, () -> responder.respond(List.of()));
        assertTrue(second.getMessage().contains("already acknowledged"));
    }

    @Test
    @DisplayName("autocomplete responder rejects responses after its deadline")
    void autocompleteResponderEnforcesDeadline() {
        long deadline = T0 + InteractionDispatcher.SLASH_ACK_DEADLINE_NANOS
                - InteractionDispatcher.AUTOCOMPLETE_SAFETY_MARGIN_NANOS;
        LongSupplier clock = () -> deadline + 1L;
        CoreAutocompleteResponder responder = coreAutocompleteResponder(deadline, clock,
                new FakeTransport());

        assertEquals(AckDeadlineState.DEADLINE_ELAPSED, responder.getAckDeadlineState());
        assertThrows(IllegalStateException.class, () -> responder.respond(List.of()));
    }

    @Test
    @DisplayName("autocomplete 10062 completes exceptionally and is classified as expired")
    void autocompleteUnknownInteractionIsReported() {
        FakeTransport transport = new FakeTransport();
        transport.autocompleteResult =
                InteractionTransport.TransportResult.unknownInteraction("10062", null);
        long deadline = T0 + InteractionDispatcher.SLASH_ACK_DEADLINE_NANOS
                - InteractionDispatcher.AUTOCOMPLETE_SAFETY_MARGIN_NANOS;
        CoreAutocompleteResponder responder =
                coreAutocompleteResponder(deadline, () -> T0 + 100L, transport);

        CompletionException error = assertThrows(
                CompletionException.class,
                () -> responder.respond(List.of()).toCompletableFuture().join());
        assertTrue(error.getCause() instanceof InteractionDeliveryException);
    }

    private static CoreAutocompleteResponder coreAutocompleteResponder(
            long deadline, LongSupplier clock, InteractionTransport transport) {
        return new CoreAutocompleteResponder(
                transport, CommandOptionType.STRING, deadline, clock);
    }

    private static <T extends Throwable> T assertThrows(Class<T> type, Runnable callable) {
        try {
            callable.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
        }
        throw new AssertionError("Expected " + type + " was not thrown");
    }

    private static final class FakeTransport implements InteractionTransport {
        int deferReplyCalls;
        int initialReplyCalls;
        int autocompleteCalls;
        CompletableFuture<InteractionTransport.TransportResult> deferReplyFuture;
        InteractionTransport.TransportResult autocompleteResult =
                InteractionTransport.TransportResult.success();

        @Override
        public void bindExtensionId(String extensionId) {
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendInitialReply(
                CommandReply reply, ResponseVisibility visibility) {
            initialReplyCalls++;
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendDeferReply(
                ResponseVisibility visibility) {
            deferReplyCalls++;
            if (deferReplyFuture != null) {
                return deferReplyFuture;
            }
            return CompletableFuture.completedFuture(InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendEditOriginal(
                CommandReply reply) {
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
                List<CommandChoice> choices) {
            autocompleteCalls++;
            return CompletableFuture.completedFuture(autocompleteResult);
        }
    }
}