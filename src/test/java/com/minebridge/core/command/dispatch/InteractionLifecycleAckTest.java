package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AckDeadlineState;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.TokenState;
import com.minebridge.api.component.ModalDefinition;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the Core interaction acknowledgement lifecycle ({@link CoreInteractionResponder}
 * and {@link JdaInteractionTransport} error classification).
 *
 * <p><strong>These are unit tests, not Discord integration tests.</strong> They use controlled
 * fakes for {@link InteractionTransport} and a deterministic {@code nanoTime} source. They prove
 * the state machine and classification behaviour of Core's own code; they do not prove that a
 * real Paper/Discord deployment acknowledges successfully.
 */
class InteractionLifecycleAckTest {

    private static final long T0 = 1_000_000_000_000L;

    // ------------------------------------------------------------------
    // Initial acknowledgement: deadline and exactly-once
    // ------------------------------------------------------------------

    @Test
    @DisplayName("initial reply succeeds and transitions PENDING -> REPLIED with ACTIVE token")
    void initialReplySucceedsAndActivatesToken() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        responder.reply(CommandReply.text("hi"), ResponseVisibility.EPHEMERAL)
                .toCompletableFuture().join();

        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());
        assertEquals(TokenState.ACTIVE, responder.getTokenState());
        assertEquals(1, transport.initialReplyCalls);
    }

    @Test
    @DisplayName("deferReply locks the requested visibility: DEFERRED_PUBLIC and DEFERRED_EPHEMERAL")
    void deferReplyProjectsDeferredStates() {
        assertEquals(AcknowledgementState.DEFERRED_PUBLIC,
                deferAndState(ResponseVisibility.PUBLIC));
        assertEquals(AcknowledgementState.DEFERRED_EPHEMERAL,
                deferAndState(ResponseVisibility.EPHEMERAL));
    }

    private static AcknowledgementState deferAndState(ResponseVisibility visibility) {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));
        responder.deferReply(visibility).toCompletableFuture().join();
        return responder.getAcknowledgementState();
    }

    @Test
    @DisplayName("duplicate initial acknowledgement is rejected deterministically")
    void duplicateInitialAckIsRejected() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();

        // Every competing initial-ACK shape must fail without issuing a second request.
        assertThrows(IllegalStateException.class,
                () -> responder.reply(CommandReply.text("dup"), ResponseVisibility.PUBLIC));
        assertThrows(IllegalStateException.class,
                () -> responder.deferReply(ResponseVisibility.PUBLIC));
        assertThrows(IllegalStateException.class, responder::deferEdit);
        assertEquals(AcknowledgementState.DEFERRED_EPHEMERAL, responder.getAcknowledgementState());
        assertEquals(1, transport.deferReplyCalls);
    }

    @Test
    @DisplayName("initial acknowledgement after the Discord deadline is rejected before dispatch")
    void initialAckAfterDeadlineIsRejected() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        // Advance past the 3s initial ACK deadline.
        clock.now = T0 + CoreInteractionResponder.INITIAL_ACK_DEADLINE_NANOS + 1L;
        assertEquals(AckDeadlineState.DEADLINE_ELAPSED, responder.getAckDeadlineState());

        assertThrows(IllegalStateException.class,
                () -> responder.reply(CommandReply.text("late"), ResponseVisibility.PUBLIC));
        assertThrows(IllegalStateException.class,
                () -> responder.deferReply(ResponseVisibility.PUBLIC));
        assertThrows(IllegalStateException.class, responder::deferEdit);
        assertTrue(transport.totalCalls() == 0, "no request must be dispatched after the deadline");
    }

    @Test
    @DisplayName("concurrent initial acknowledgements produce exactly one dispatch attempt")
    void concurrentInitialAcksProduceExactlyOneDispatch() throws Exception {
        int threads = 8;
        for (int attempt = 0; attempt < 64; attempt++) {
            FakeTransport transport = new FakeTransport();
            FakeClock clock = new FakeClock(T0);
            CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger wins = new AtomicInteger(0);
            List<RuntimeException> losses = java.util.Collections.synchronizedList(new ArrayList<>());
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();
                        wins.incrementAndGet();
                    } catch (IllegalStateException expectedLoss) {
                        losses.add(expectedLoss);
                    } catch (RuntimeException ex) {
                        losses.add(ex);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            pool.awaitTermination(5L, TimeUnit.SECONDS);

            assertEquals(1, wins.get(), "exactly one concurrent ACK must win");
            assertEquals(threads - 1, losses.size(), "all other ACKs must fail explicitly");
            losses.forEach(ex -> assertThrows(IllegalStateException.class, () -> { throw ex; }));
            assertEquals(1, transport.deferReplyCalls, "exactly one dispatch must reach the transport");
        }
    }

    // ------------------------------------------------------------------
    // Error classification
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Discord 10062 is terminal: no further acknowledgement or post-ACK op is allowed")
    void unknownInteraction10062IsTerminal() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        transport.initialReplyResult =
                InteractionTransport.TransportResult.unknownInteraction("Discord 10062", null);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> responder.reply(CommandReply.text("x"), ResponseVisibility.PUBLIC)
                        .toCompletableFuture().join());
        InteractionDeliveryException delivery =
                (InteractionDeliveryException) failure.getCause();
        assertSame(InteractionFailureReason.INTERACTION_EXPIRED, delivery.getReason());

        assertEquals(TokenState.DISCORD_EXPIRED, responder.getTokenState());
        // The state must NOT have reopened to PENDING: a retry would be a second initial ACK.
        assertEquals(AcknowledgementState.UNCERTAIN, responder.getAcknowledgementState());

        assertThrows(IllegalStateException.class,
                () -> responder.deferReply(ResponseVisibility.PUBLIC));
        assertThrows(IllegalStateException.class,
                () -> responder.editOriginal(CommandReply.text("y")));
        assertThrows(IllegalStateException.class,
                () -> responder.sendFollowup(CommandReply.text("z"), ResponseVisibility.EPHEMERAL));
    }

    @Test
    @DisplayName("Discord 10008 is classified as an API error, not as an expired interaction")
    void unknownMessage10008IsApiError() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        transport.editOriginalResult =
                InteractionTransport.TransportResult.unknownMessage("Discord 10008", null);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();
        CompletionException failure = assertThrows(CompletionException.class,
                () -> responder.editOriginal(CommandReply.text("edited"))
                        .toCompletableFuture().join());
        InteractionDeliveryException delivery =
                (InteractionDeliveryException) failure.getCause();
        assertSame(InteractionFailureReason.DISCORD_API_ERROR, delivery.getReason());
        assertEquals(AcknowledgementState.DELETED, responder.getAcknowledgementState());
    }

    @Test
    @DisplayName("rate limiting, permission and network failures keep their own classifications")
    void rateLimitPermissionAndNetworkFailuresAreDistinct() {
        record Case(InteractionTransport.TransportResult result,
                    InteractionFailureReason expected,
                    boolean debenReponPENDING) {}

        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        transport.initialReplyResult =
                InteractionTransport.TransportResult.rateLimited("HTTP 429", null);
        CoreInteractionResponder rateLimited =
                new CoreInteractionResponder(transport, T0, clock);
        CompletionException rateEx = assertThrows(CompletionException.class,
                () -> rateLimited.reply(CommandReply.text("x"), ResponseVisibility.PUBLIC)
                        .toCompletableFuture().join());
        assertSame(InteractionFailureReason.RATE_LIMITED,
                ((InteractionDeliveryException) rateEx.getCause()).getReason());
        // A definitive rejection means nothing landed, so PENDING may safely reopen.
        assertEquals(AcknowledgementState.PENDING, rateLimited.getAcknowledgementState());

        FakeTransport permTransport = new FakeTransport();
        permTransport.initialReplyResult =
                InteractionTransport.TransportResult.permissionDenied("HTTP 403", null);
        CoreInteractionResponder perm =
                new CoreInteractionResponder(permTransport, T0, clock);
        CompletionException permEx = assertThrows(CompletionException.class,
                () -> perm.reply(CommandReply.text("x"), ResponseVisibility.PUBLIC)
                        .toCompletableFuture().join());
        assertSame(InteractionFailureReason.PERMISSION_OR_ACCESS_FAILURE,
                ((InteractionDeliveryException) permEx.getCause()).getReason());

        FakeTransport netTransport = new FakeTransport();
        netTransport.initialReplyResult =
                InteractionTransport.TransportResult.networkFailure("connect reset", null);
        CoreInteractionResponder net =
                new CoreInteractionResponder(netTransport, T0, clock);
        CompletionException netEx = assertThrows(CompletionException.class,
                () -> net.reply(CommandReply.text("x"), ResponseVisibility.PUBLIC)
                        .toCompletableFuture().join());
        assertSame(InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE,
                ((InteractionDeliveryException) netEx.getCause()).getReason());
        // The network outcome is ambiguous: never reopen the initial ACK.
        assertEquals(AcknowledgementState.UNCERTAIN, net.getAcknowledgementState());
        assertEquals(TokenState.BEFORE_ACK, net.getTokenState());
    }

    @Test
    @DisplayName("ambiguous initial-ACK failure enters UNCERTAIN and forbids blind retries and follow-ups")
    void ambiguousFailureEntersUncertainAndForbidsRetry() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        transport.deferReplyResult =
                InteractionTransport.TransportResult.ambiguousFailure("socket timeout", null);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> responder.deferReply(ResponseVisibility.EPHEMERAL)
                        .toCompletableFuture().join());
        InteractionDeliveryException delivery =
                (InteractionDeliveryException) failure.getCause();
        assertSame(InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE, delivery.getReason());

        // No blind initial retry is permitted.
        assertThrows(IllegalStateException.class,
                () -> responder.deferReply(ResponseVisibility.PUBLIC));
        // Follow-ups are forbidden while UNCERTAIN.
        assertThrows(IllegalStateException.class,
                () -> responder.sendFollowup(CommandReply.text("f"), ResponseVisibility.EPHEMERAL));
        // Best-effort edit remains allowed so the handler can reconcile with Discord.
        clock.now = T0 + 1_000L;
        transport.editOriginalResult = InteractionTransport.TransportResult.success();
        responder.editOriginal(CommandReply.text("reconcile")).toCompletableFuture().join();
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());
        assertEquals(TokenState.ACTIVE, responder.getTokenState());
    }

    @Test
    @DisplayName("Core internal failure before dispatch completes exceptionally with CORE_INTERNAL_ERROR")
    void failureBeforeDispatchIsCoreInternalError() {
        FakeTransport transport = new FakeTransport();
        transport.throwOnInitial = new IllegalStateException("serializer blew up");
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));

        List<InteractionFailureReason> observed = new ArrayList<>();
        responder.setDeliveryFailureObserver(observed::add);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> responder.reply(CommandReply.text("x"), ResponseVisibility.PUBLIC)
                        .toCompletableFuture().join());
        assertSame(InteractionFailureReason.CORE_INTERNAL_ERROR,
                ((InteractionDeliveryException) failure.getCause()).getReason());
        assertEquals(List.of(InteractionFailureReason.CORE_INTERNAL_ERROR), observed);
        // Nothing was dispatched, so the interaction may still be acknowledged.
        assertEquals(AcknowledgementState.PENDING, responder.getAcknowledgementState());
    }

    // ------------------------------------------------------------------
    // Deferred responses, edit original, follow-ups
    // ------------------------------------------------------------------

    @Test
    @DisplayName("deferred response can be edited exactly and then get follow-ups")
    void deferredResponseEditingThenFollowup() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();
        responder.editOriginal(CommandReply.text("result")).toCompletableFuture().join();
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());

        responder.sendFollowup(CommandReply.text("more"), ResponseVisibility.PUBLIC)
                .toCompletableFuture().join();
        assertEquals(1, transport.editOriginalCalls);
        assertEquals(1, transport.followupCalls);
    }

    @Test
    @DisplayName("second edit of the original response while deferred is allowed")
    void repeatedEditsWhileDeferredAreAllowed() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));
        responder.deferReply(ResponseVisibility.PUBLIC).toCompletableFuture().join();
        responder.editOriginal(CommandReply.text("one")).toCompletableFuture().join();
        responder.editOriginal(CommandReply.text("two")).toCompletableFuture().join();
        assertEquals(2, transport.editOriginalCalls);
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());
    }

    @Test
    @DisplayName("follow-up while still deferred is rejected instead of silently dropped")
    void followupWhileDeferredIsRejected() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));
        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();

        assertThrows(IllegalStateException.class,
                () -> responder.sendFollowup(CommandReply.text("early"),
                        ResponseVisibility.PUBLIC));
        assertEquals(0, transport.followupCalls);
    }

    @Test
    @DisplayName("follow-up delivery failure is surfaced to the caller and the observer")
    void followupFailureIsSurfaced() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        transport.followupResult =
                InteractionTransport.TransportResult.networkFailure("timeout", null);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);
        List<InteractionFailureReason> observed = new ArrayList<>();
        responder.setDeliveryFailureObserver(observed::add);

        responder.deferReply(ResponseVisibility.EPHEMERAL).toCompletableFuture().join();
        responder.editOriginal(CommandReply.text("ok")).toCompletableFuture().join();

        CompletionException failure = assertThrows(CompletionException.class,
                () -> responder.sendFollowup(CommandReply.text("late"), ResponseVisibility.PUBLIC)
                        .toCompletableFuture().join());
        assertSame(InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE,
                ((InteractionDeliveryException) failure.getCause()).getReason());
        assertEquals(List.of(InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE), observed);
        // The interaction itself remains usable.
        assertEquals(TokenState.ACTIVE, responder.getTokenState());
    }

    @Test
    @DisplayName("delete original transitions to DELETED and a second delete is rejected")
    void deleteOriginalIsIdempotentGuarded() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));
        responder.deferReply(ResponseVisibility.PUBLIC).toCompletableFuture().join();
        responder.deleteOriginal().toCompletableFuture().join();
        assertEquals(AcknowledgementState.DELETED, responder.getAcknowledgementState());
        assertThrows(IllegalStateException.class, responder::deleteOriginal);
    }

    @Test
    @DisplayName("local token lifetime expiry forbids further post-ACK operations")
    void localTokenExpiryGuardsPostAck() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);
        responder.deferReply(ResponseVisibility.PUBLIC).toCompletableFuture().join();

        clock.now = T0 + CoreInteractionResponder.TOKEN_LIFETIME_NANOS + 1L;
        assertEquals(TokenState.LOCALLY_EXPIRED, responder.getTokenState());
        assertThrows(IllegalStateException.class,
                () -> responder.editOriginal(CommandReply.text("stale")));
    }

    // ------------------------------------------------------------------
    // Component ACK lifecycle parity
    // ------------------------------------------------------------------

    @Test
    @DisplayName("component deferEdit allows follow-up and then edit, mirroring the slash lifecycle")
    void componentDeferEditLifecycle() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));

        responder.deferEdit().toCompletableFuture().join();
        assertEquals(AcknowledgementState.DEFERRED_EDIT, responder.getAcknowledgementState());
        assertThrows(IllegalStateException.class, responder::deferEdit);

        responder.sendFollowup(CommandReply.text("follow"), ResponseVisibility.EPHEMERAL)
                .toCompletableFuture().join();
        responder.editOriginal(CommandReply.text("updated")).toCompletableFuture().join();
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());
    }

    @Test
    @DisplayName("component showModal is terminal and rejects every competing operation")
    void componentShowModalIsTerminal() {
        FakeTransport transport = new FakeTransport();
        CoreInteractionResponder responder =
                new CoreInteractionResponder(transport, T0, new FakeClock(T0));
        ModalDefinition modal = ModalDefinition.builder()
                .localId("m1").title("T")
                .addField(com.minebridge.api.component.TextInputField.builder()
                        .localId("f1").label("L1").build())
                .build();

        responder.showModal(modal).toCompletableFuture().join();
        assertEquals(AcknowledgementState.MODAL_SHOWN, responder.getAcknowledgementState());
        assertThrows(IllegalStateException.class, () -> responder.showModal(modal));
        assertThrows(IllegalStateException.class,
                () -> responder.editOriginal(CommandReply.text("no")));
        assertThrows(IllegalStateException.class,
                () -> responder.sendFollowup(CommandReply.text("no"), ResponseVisibility.EPHEMERAL));
        assertThrows(IllegalStateException.class, responder::deleteOriginal);
        assertThrows(IllegalStateException.class, responder::deferEdit);
    }

    @Test
    @DisplayName("component 10062 is also terminal")
    void componentUnknownInteractionIsTerminal() {
        FakeTransport transport = new FakeTransport();
        FakeClock clock = new FakeClock(T0);
        transport.deferEditResult =
                InteractionTransport.TransportResult.unknownInteraction("Discord 10062", null);
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, T0, clock);

        CompletionException failure = assertThrows(CompletionException.class,
                () -> responder.deferEdit().toCompletableFuture().join());
        assertSame(InteractionFailureReason.INTERACTION_EXPIRED,
                ((InteractionDeliveryException) failure.getCause()).getReason());
        assertEquals(TokenState.DISCORD_EXPIRED, responder.getTokenState());
        assertEquals(AcknowledgementState.UNCERTAIN, responder.getAcknowledgementState());
    }

    // ------------------------------------------------------------------
    // Transport error classification
    // ------------------------------------------------------------------

    @Test
    @DisplayName("transport classification distinguishes 10008, 10062, 429, 403, 5xx and IO errors")
    void transportClassificationIsSpecific() {
        assertUnknownInteraction(classifyOf(responseException(10062, 400, "Unknown Interaction")));
        assertUnknownInteraction(classifyOf(responseException(10062, -1, "Unknown Interaction")));
        assertApiError(classifyOf(responseException(10008, 404, "Unknown Message")));
        assertRateLimited(classifyOf(responseException(0, 429, "Too Many Requests")));
        assertRateLimited(classifyOf(responseException(20028, 400, "channel write rate limit")));
        assertPermission(classifyOf(responseException(0, 403, "Missing Permissions")));
        assertPermission(classifyOf(responseException(50013, 403, "Missing Permissions")));
        assertPermission(
                classifyOf(new FakePermissionException(Permission.MESSAGE_SEND, "Missing Permissions")));
        assertAmbiguous(classifyOf(responseException(0, 500, "server error")));
        assertAmbiguous(classifyOf(responseException(0, 502, "bad gateway")));
        assertNetwork(classifyOf(new java.io.IOException("connection reset")));
        assertNetwork(classifyOf(new java.util.concurrent.CancellationException()));
        assertNetwork(classifyOf(new java.net.SocketTimeoutException("read timed out")));
    }

    @Test
    @DisplayName("transport classification never treats a callback bug as a delivered interaction")
    void transportCallbackBugIsNotDeliverySuccess() {
        InteractionTransport.TransportResult result =
                classifyOf(new IllegalStateException("callback exploded"));
        assertEquals(InteractionTransport.TransportResult.Status.NETWORK_FAILURE, result.status());
        assertEquals(InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE, result.failureReason());
    }

    // ------------------------------------------------------------------
    // Test doubles
    // ------------------------------------------------------------------

    private static InteractionTransport.TransportResult classifyOf(Throwable error) {
        try {
            java.lang.reflect.Method method = JdaInteractionTransport.class
                    .getDeclaredMethod("classifyError", Throwable.class);
            method.setAccessible(true);
            return (InteractionTransport.TransportResult) method.invoke(null, error);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("classifyError is not reachable for testing", ex);
        }
    }

    /**
     * Builds a real {@link ErrorResponseException} whose Discord error code comes from a JSON
     * body exactly as Discord sends it, while the HTTP status is what Core classified on.
     * No network I/O is involved.
     */
    private static ErrorResponseException responseException(int code, int httpCode, String meaning) {
        DataObject body = DataObject.empty();
        return ErrorResponseException.create(
                ErrorResponse.fromCode(code), new JsonResponse(httpCode, code, meaning));
    }

    private static void assertUnknownInteraction(InteractionTransport.TransportResult r) {
        assertEquals(InteractionTransport.TransportResult.Status.UNKNOWN_INTERACTION_10062, r.status());
        assertSame(InteractionFailureReason.INTERACTION_EXPIRED, r.failureReason());
    }

    private static void assertApiError(InteractionTransport.TransportResult r) {
        assertEquals(InteractionTransport.TransportResult.Status.UNKNOWN_MESSAGE_10008, r.status());
        assertSame(InteractionFailureReason.DISCORD_API_ERROR, r.failureReason());
    }

    private static void assertRateLimited(InteractionTransport.TransportResult r) {
        assertEquals(InteractionTransport.TransportResult.Status.RATE_LIMITED, r.status());
        assertSame(InteractionFailureReason.RATE_LIMITED, r.failureReason());
    }

    private static void assertPermission(InteractionTransport.TransportResult r) {
        assertEquals(InteractionTransport.TransportResult.Status.PERMISSION_DENIED, r.status());
        assertSame(InteractionFailureReason.PERMISSION_OR_ACCESS_FAILURE, r.failureReason());
    }

    private static void assertNetwork(InteractionTransport.TransportResult r) {
        assertEquals(InteractionTransport.TransportResult.Status.NETWORK_FAILURE, r.status());
        assertSame(InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE, r.failureReason());
    }

    private static void assertAmbiguous(InteractionTransport.TransportResult r) {
        assertEquals(InteractionTransport.TransportResult.Status.AMBIGUOUS_FAILURE, r.status());
        assertSame(InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE, r.failureReason());
    }

    /**
     * Response double that reports a Discord-style JSON error body so
     * {@link ErrorResponseException#create} derives the intended Discord error code.
     */
    private static final class JsonResponse extends Response {
        private final int discordCode;
        private final String meaning;
        private final int httpCode;

        JsonResponse(int httpCode, int discordCode, String meaning) {
            super(null, httpCode, "status", -1L, Set.of());
            this.httpCode = httpCode;
            this.discordCode = discordCode;
            this.meaning = meaning;
        }

        @Override
        public Optional<DataObject> optObject() {
            return Optional.of(DataObject.empty()
                    .put("code", discordCode)
                    .put("message", meaning));
        }

        @Override
        public DataObject getObject() {
            return optObject().orElseThrow(IllegalStateException::new);
        }

        @Override
        public boolean isError() {
            return httpCode >= 400;
        }

        @Override
        public String getString() {
            return "{\"code\":" + discordCode + ",\"message\":\"" + meaning + "\"}";
        }

        @Override
        public Exception getException() {
            return null;
        }

        @Override
        public int hashCode() {
            return httpCode * 31 + discordCode;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof JsonResponse && equalsResponse((JsonResponse) other);
        }

        private boolean equalsResponse(JsonResponse other) {
            return httpCode == other.httpCode && discordCode == other.discordCode;
        }
    }

    /** PermissionException has only protected constructors; expose one for classification tests. */
    private static final class FakePermissionException extends PermissionException {
        private static final long serialVersionUID = 1L;

        private FakePermissionException(Permission permission, String reason) {
            super(permission, reason);
        }
    }

    /** Deterministic monotonic clock with no wall-clock coupling. */
    private static final class FakeClock implements java.util.function.LongSupplier {
        long now;

        FakeClock(long now) {
            this.now = now;
        }

        @Override
        public long getAsLong() {
            return now;
        }
    }

    /**
     * Controlled fake transport. Each operation returns an already-settled future so tests
     * never sleep and never depend on real I/O.
     */
    private static final class FakeTransport implements InteractionTransport {
        int initialReplyCalls;
        int deferReplyCalls;
        int deferEditCalls;
        int editOriginalCalls;
        int followupCalls;
        int deleteOriginalCalls;
        int showModalCalls;
        int autocompleteCalls;

        InteractionTransport.TransportResult initialReplyResult =
                InteractionTransport.TransportResult.success();
        InteractionTransport.TransportResult deferReplyResult =
                InteractionTransport.TransportResult.success();
        InteractionTransport.TransportResult deferEditResult =
                InteractionTransport.TransportResult.success();
        InteractionTransport.TransportResult editOriginalResult =
                InteractionTransport.TransportResult.success();
        InteractionTransport.TransportResult followupResult =
                InteractionTransport.TransportResult.success();
        InteractionTransport.TransportResult showModalResult =
                InteractionTransport.TransportResult.success();
        RuntimeException throwOnInitial;
        RuntimeException throwOnEdit;
        RuntimeException throwOnFollowup;

        int totalCalls() {
            return initialReplyCalls + deferReplyCalls + deferEditCalls
                    + editOriginalCalls + followupCalls + deleteOriginalCalls
                    + showModalCalls + autocompleteCalls;
        }

        @Override
        public void bindExtensionId(String extensionId) {
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendInitialReply(
                CommandReply reply, ResponseVisibility visibility) {
            initialReplyCalls++;
            if (throwOnInitial != null) {
                throw throwOnInitial;
            }
            return CompletableFuture.completedFuture(initialReplyResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendDeferReply(
                ResponseVisibility visibility) {
            deferReplyCalls++;
            return CompletableFuture.completedFuture(deferReplyResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendDeferEdit() {
            deferEditCalls++;
            return CompletableFuture.completedFuture(deferEditResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendShowModal(
                ModalDefinition modal) {
            showModalCalls++;
            return CompletableFuture.completedFuture(showModalResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendEditOriginal(
                CommandReply reply) {
            editOriginalCalls++;
            if (throwOnEdit != null) {
                throw throwOnEdit;
            }
            return CompletableFuture.completedFuture(editOriginalResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendDeleteOriginal() {
            deleteOriginalCalls++;
            return CompletableFuture.completedFuture(
                    InteractionTransport.TransportResult.success());
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendFollowup(
                CommandReply reply, ResponseVisibility visibility) {
            followupCalls++;
            if (throwOnFollowup != null) {
                throw throwOnFollowup;
            }
            return CompletableFuture.completedFuture(followupResult);
        }

        @Override
        public CompletableFuture<InteractionTransport.TransportResult> sendAutocompleteChoices(
                List<com.minebridge.api.command.CommandChoice> choices) {
            autocompleteCalls++;
            return CompletableFuture.completedFuture(
                    InteractionTransport.TransportResult.success());
        }
    }
}