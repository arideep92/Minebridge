package com.minebridge.core.command.resilience;

import com.minebridge.core.command.sync.ScopeKey;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Formats structured diagnostic log messages while redacting sensitive secrets such as
 * Discord bot tokens, interaction tokens, and webhook URLs.
 */
public final class DiagnosticContext {

    private static final Pattern WEBHOOK_URL_PATTERN = Pattern.compile(
            "https?://(?:ptb\\.|canary\\.)?discord(?:app)?\\.com/api(?:/v\\d+)?/webhooks/[^\\s\"']+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERACTION_CALLBACK_PATTERN = Pattern.compile(
            "https?://(?:ptb\\.|canary\\.)?discord(?:app)?\\.com/api(?:/v\\d+)?/interactions/\\d+/[^/\\s\"']+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BOT_TOKEN_PATTERN = Pattern.compile(
            "[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{20,}");

    private DiagnosticContext() {
    }

    public static String formatInteraction(
            long interactionId,
            String extensionId,
            String commandName,
            ScopeKey scope,
            long generation,
            String message) {
        StringBuilder sb = new StringBuilder();
        sb.append("[interactionId=").append(Long.toUnsignedString(interactionId))
                .append(" extensionId=").append(safeToken(extensionId))
                .append(" command=").append(safeToken(commandName))
                .append(" scope=").append(scope != null ? scope : "unknown")
                .append(" gen=").append(generation)
                .append("] ");
        sb.append(redact(message));
        return sb.toString();
    }

    public static String formatSync(
            ScopeKey scope,
            long desiredRevision,
            long syncedRevision,
            String message) {
        return "[scope=" + (scope != null ? scope : "unknown")
                + " desiredRev=" + desiredRevision
                + " syncedRev=" + syncedRevision
                + "] " + redact(message);
    }

    public static String redact(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String sanitized = WEBHOOK_URL_PATTERN.matcher(raw).replaceAll("[REDACTED_WEBHOOK_URL]");
        sanitized = INTERACTION_CALLBACK_PATTERN.matcher(sanitized).replaceAll("[REDACTED_INTERACTION_URL]");
        sanitized = BOT_TOKEN_PATTERN.matcher(sanitized).replaceAll("[REDACTED_TOKEN]");
        return sanitized;
    }

    private static String safeToken(String value) {
        return Objects.requireNonNullElse(value, "unknown");
    }
}
