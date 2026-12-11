package com.minebridge.core.command.resilience;

import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.core.command.dispatch.InteractionTransport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailureClassificationTest {

    // Synthetic fixture assembled at runtime (never a real token, and never written as a
    // single literal) so GitHub secret scanning does not flag the test source. The joined
    // value still matches DiagnosticContext's bot-token pattern, which is what the
    // redaction tests below exercise.
    private static final String BOT_TOKEN = String.join(".",
            "syntheticBotTokenPartOne123",
            "syntheticPartTwo",
            "syntheticBotTokenPartThree456");
    private static final String INTERACTION_URL =
            "https://discord.com/api/v10/interactions/123456789012345678/interactiontokenvalue";

    @Test
    @DisplayName("delivery exceptions are classified by their reason, not by generic wrapping")
    void deliveryFailuresAreClassifiedByReason() {
        assertEquals(InteractionFailureClassifier.Category.INTERACTION_EXPIRED,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.INTERACTION_EXPIRED)));
        assertEquals(InteractionFailureClassifier.Category.RATE_LIMITED,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.RATE_LIMITED)));
        assertEquals(InteractionFailureClassifier.Category.PERMISSION_OR_ACCESS,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.PERMISSION_OR_ACCESS_FAILURE)));
        assertEquals(InteractionFailureClassifier.Category.DISCORD_API_ERROR,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.DISCORD_API_ERROR)));
        assertEquals(InteractionFailureClassifier.Category.TRANSPORT_OR_NETWORK,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.NETWORK_OR_TRANSPORT_FAILURE)));
        assertEquals(InteractionFailureClassifier.Category.TRANSPORT_OR_NETWORK,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.AMBIGUOUS_TRANSPORT_FAILURE)));
        assertEquals(InteractionFailureClassifier.Category.CORE_INTERNAL_ERROR,
                InteractionFailureClassifier.categoryOf(
                        deliveryOf(InteractionFailureReason.CORE_INTERNAL_ERROR)));
    }

    @Test
    @DisplayName("a handler exception is never classified as an expired interaction")
    void handlerExceptionIsNotExpired() {
        assertEquals(InteractionFailureClassifier.Category.HANDLER_EXCEPTION,
                InteractionFailureClassifier.categoryOf(new IllegalStateException("boom")));
        assertEquals(InteractionFailureClassifier.Category.HANDLER_EXCEPTION,
                InteractionFailureClassifier.categoryOf(
                        new CompletionException(new NullPointerException("npe"))));
    }

    @Test
    @DisplayName("a nested delivery exception is unwrapped through CompletionException")
    void nestedDeliveryExceptionIsUnwrapped() {
        Throwable nested = new CompletionException(
                new CompletionException(
                        deliveryOf(InteractionFailureReason.INTERACTION_EXPIRED)));
        assertEquals(InteractionFailureClassifier.Category.INTERACTION_EXPIRED,
                InteractionFailureClassifier.categoryOf(nested));
    }

    @Test
    @DisplayName("transport statuses map to categories and rate limiting is not generic")
    void transportStatusesAreClassified() {
        assertEquals(InteractionFailureClassifier.Category.INTERACTION_EXPIRED,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.UNKNOWN_INTERACTION_10062));
        assertEquals(InteractionFailureClassifier.Category.DISCORD_API_ERROR,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.UNKNOWN_MESSAGE_10008));
        assertEquals(InteractionFailureClassifier.Category.RATE_LIMITED,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.RATE_LIMITED));
        assertEquals(InteractionFailureClassifier.Category.PERMISSION_OR_ACCESS,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.PERMISSION_DENIED));
        assertEquals(InteractionFailureClassifier.Category.TRANSPORT_OR_NETWORK,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.NETWORK_FAILURE));
        assertEquals(InteractionFailureClassifier.Category.TRANSPORT_OR_NETWORK,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.AMBIGUOUS_FAILURE));
        assertEquals(InteractionFailureClassifier.Category.DISCORD_API_ERROR,
                InteractionFailureClassifier.categoryOf(
                        InteractionTransport.TransportResult.Status.DEFINITIVE_4XX));
    }

    @Test
    @DisplayName("stack traces are retained for unexpected and internal failures only")
    void stackTraceRetentionIsCategoryDriven() {
        assertTrue(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.HANDLER_EXCEPTION));
        assertTrue(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.CORE_INTERNAL_ERROR));
        assertTrue(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.TRANSPORT_OR_NETWORK));
        assertTrue(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.PERMISSION_OR_ACCESS));
        // Expected, transient or operational outcomes do not need a stack trace.
        assertFalse(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.INTERACTION_EXPIRED));
        assertFalse(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.RATE_LIMITED));
        assertFalse(InteractionFailureClassifier.retainsStackTrace(
                InteractionFailureClassifier.Category.HANDLER_TIMEOUT));

        assertEquals(InteractionFailureClassifier.Severity.WARNING,
                InteractionFailureClassifier.severityOf(
                        InteractionFailureClassifier.Category.INTERACTION_EXPIRED));
        assertEquals(InteractionFailureClassifier.Severity.INTERNAL,
                InteractionFailureClassifier.severityOf(
                        InteractionFailureClassifier.Category.HANDLER_EXCEPTION));
    }

    @Test
    @DisplayName("redacted stack traces preserve the trace but never print secrets")
    void redactedStackTraceKeepsFramesAndRedactsSecrets() {
        Throwable error = new IllegalStateException(
                "failed with token " + BOT_TOKEN + " and callback " + INTERACTION_URL);
        String redacted = DiagnosticContext.redactedStackTrace(error);

        assertTrue(redacted.contains("IllegalStateException"), "the trace must be preserved");
        assertTrue(redacted.contains("at "), "stack frames must be preserved");
        assertFalse(redacted.contains(BOT_TOKEN), "bot tokens must never be logged");
        assertFalse(redacted.contains(INTERACTION_URL), "interaction tokens must never be logged");
        assertFalse(redacted.contains("interactiontokenvalue"));
        assertTrue(redacted.contains("[REDACTED_TOKEN]") || redacted.contains("[REDACTED"));
    }

    @Test
    @DisplayName("a null failure redacts to an empty string rather than failing")
    void redactedStackTraceHandlesNulls() {
        assertEquals("", DiagnosticContext.redactedStackTrace(null));
        assertEquals("", DiagnosticContext.redact(null));
        assertEquals("", DiagnosticContext.redact(""));
    }

    @Test
    @DisplayName("interaction diagnostics carry safe context and never the interaction token")
    void formatInteractionIsSafe() {
        String formatted = DiagnosticContext.formatInteraction(
                123456789012345678L,
                "ext-a",
                "/link",
                com.minebridge.core.command.sync.ScopeKey.global(),
                4L,
                "delivery " + BOT_TOKEN);

        assertTrue(formatted.contains("interactionId=123456789012345678"));
        assertTrue(formatted.contains("extensionId=ext-a"));
        assertTrue(formatted.contains("command=/link"));
        assertTrue(formatted.contains("gen=4"));
        assertFalse(formatted.contains(BOT_TOKEN));
        assertTrue(formatted.contains("[REDACTED_TOKEN]"));
    }

    private static InteractionDeliveryException deliveryOf(InteractionFailureReason reason) {
        return new InteractionDeliveryException(reason, "synthetic " + reason);
    }
}