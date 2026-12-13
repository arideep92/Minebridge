package com.minebridge.core.discord;

import com.minebridge.api.discord.DiscordOperationResult;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.requests.ErrorResponse;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Maps JDA exceptions to safe, non-secret {@link DiscordOperationResult} outcomes.
 */
final class CoreDiscordExceptionMapper {
    private CoreDiscordExceptionMapper() {
    }

    static DiscordOperationResult map(Throwable failure) {
        Throwable cause = unwrap(failure);
        if (cause instanceof PermissionException) {
            return DiscordOperationResult.permissionDenied("Missing Discord permission");
        }
        if (cause instanceof RateLimitedException) {
            return DiscordOperationResult.rateLimited("Discord rate limit reached");
        }
        if (cause instanceof TimeoutException) {
            return DiscordOperationResult.failed("Discord request timed out");
        }
        if (cause instanceof ErrorResponseException err) {
            ErrorResponse response = err.getErrorResponse();
            if (response == ErrorResponse.CANNOT_SEND_TO_USER) {
                return DiscordOperationResult.blocked("Recipient has direct messages disabled");
            }
            if (response == ErrorResponse.UNKNOWN_USER
                    || response == ErrorResponse.UNKNOWN_MEMBER
                    || response == ErrorResponse.UNKNOWN_ROLE
                    || response == ErrorResponse.UNKNOWN_GUILD) {
                return DiscordOperationResult.notFound(response.name());
            }
            if (response == ErrorResponse.MISSING_PERMISSIONS
                    || response == ErrorResponse.MISSING_ACCESS) {
                return DiscordOperationResult.permissionDenied(response.name());
            }
            if (err.getErrorCode() == 429) {
                return DiscordOperationResult.rateLimited("Discord HTTP 429");
            }
            return DiscordOperationResult.failed("Discord API error " + err.getErrorCode());
        }
        return DiscordOperationResult.failed(
                cause == null ? "Unknown error" : cause.getClass().getSimpleName());
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
