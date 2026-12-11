package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.component.ModalDefinition;
import com.minebridge.core.command.component.JdaComponentSerializer;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.callbacks.IMessageEditCallback;
import net.dv8tion.jda.api.interactions.callbacks.IModalCallback;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.WebhookMessageEditAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-blocking JDA {@link InteractionTransport} using {@code RestAction#queue}.
 */
public final class JdaInteractionTransport implements InteractionTransport {

    private final IReplyCallback replyCallback;
    private final CommandAutoCompleteInteraction autocompleteCallback;
    private volatile InteractionHook hook;
    private volatile String extensionId;

    public JdaInteractionTransport(IReplyCallback replyCallback) {
        this.replyCallback = Objects.requireNonNull(replyCallback, "replyCallback must not be null");
        this.autocompleteCallback = null;
        this.hook = replyCallback.getHook();
    }

    public JdaInteractionTransport(CommandAutoCompleteInteraction autocompleteCallback) {
        this.replyCallback = null;
        this.autocompleteCallback = Objects.requireNonNull(
                autocompleteCallback, "autocompleteCallback must not be null");
    }

    @Override
    public void bindExtensionId(String extensionId) {
        this.extensionId = extensionId;
    }

    @Override
    public CompletableFuture<TransportResult> sendInitialReply(
            CommandReply reply, ResponseVisibility visibility) {
        if (replyCallback == null) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("Not a reply interaction", null));
        }
        List<ActionRow> rows = JdaComponentSerializer.toJdaActionRows(extensionId, reply.getComponents());
        ReplyCallbackAction action = replyCallback.reply(reply.getContent())
                .setEphemeral(visibility == ResponseVisibility.EPHEMERAL);
        if (!rows.isEmpty()) {
            action = action.setComponents(rows);
        }
        return queueAction(action);
    }

    @Override
    public CompletableFuture<TransportResult> sendDeferReply(ResponseVisibility visibility) {
        if (replyCallback == null) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("Not a reply interaction", null));
        }
        return queueAction(replyCallback.deferReply(visibility == ResponseVisibility.EPHEMERAL));
    }

    @Override
    public CompletableFuture<TransportResult> sendDeferEdit() {
        if (!(replyCallback instanceof IMessageEditCallback editCallback)) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("Not a message component interaction", null));
        }
        return queueAction(editCallback.deferEdit());
    }

    @Override
    public CompletableFuture<TransportResult> sendShowModal(ModalDefinition modal) {
        if (!(replyCallback instanceof IModalCallback modalCallback)) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("Interaction does not support modals", null));
        }
        return queueAction(modalCallback.replyModal(JdaComponentSerializer.toJdaModal(extensionId, modal)));
    }

    @Override
    public CompletableFuture<TransportResult> sendEditOriginal(CommandReply reply) {
        InteractionHook activeHook = resolveHook();
        if (activeHook == null) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("InteractionHook unavailable", null));
        }
        List<ActionRow> rows = JdaComponentSerializer.toJdaActionRows(extensionId, reply.getComponents());
        WebhookMessageEditAction<?> action = activeHook.editOriginal(reply.getContent());
        if (!rows.isEmpty()) {
            action = action.setComponents(rows);
        }
        return queueAction(action);
    }

    @Override
    public CompletableFuture<TransportResult> sendDeleteOriginal() {
        InteractionHook activeHook = resolveHook();
        if (activeHook == null) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("InteractionHook unavailable", null));
        }
        return queueAction(activeHook.deleteOriginal());
    }

    @Override
    public CompletableFuture<TransportResult> sendFollowup(
            CommandReply reply, ResponseVisibility visibility) {
        InteractionHook activeHook = resolveHook();
        if (activeHook == null) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("InteractionHook unavailable", null));
        }
        List<ActionRow> rows = JdaComponentSerializer.toJdaActionRows(extensionId, reply.getComponents());
        WebhookMessageCreateAction<?> action = activeHook.sendMessage(reply.getContent())
                .setEphemeral(visibility == ResponseVisibility.EPHEMERAL);
        if (!rows.isEmpty()) {
            action = action.addComponents(rows);
        }
        return queueAction(action);
    }

    @Override
    public CompletableFuture<TransportResult> sendAutocompleteChoices(List<CommandChoice> choices) {
        if (autocompleteCallback == null) {
            return CompletableFuture.completedFuture(
                    TransportResult.definitiveError("Not an autocomplete interaction", null));
        }
        List<Command.Choice> jdaChoices = new ArrayList<>(choices.size());
        for (CommandChoice choice : choices) {
            jdaChoices.add(switch (choice) {
                case CommandChoice.StringChoice sc -> new Command.Choice(sc.name(), sc.value());
                case CommandChoice.IntegerChoice ic -> new Command.Choice(ic.name(), ic.value());
                case CommandChoice.NumberChoice nc -> new Command.Choice(nc.name(), nc.value());
            });
        }
        return queueAction(autocompleteCallback.replyChoices(jdaChoices));
    }

    private InteractionHook resolveHook() {
        if (hook == null && replyCallback != null) {
            hook = replyCallback.getHook();
        }
        return hook;
    }

    /**
     * Bridges a JDA {@link RestAction} callback pair into a single {@link CompletableFuture},
     * guaranteeing at most one completion even if JDA or the closure invokes a callback
     * more than once or throws from a callback.
     */
    private static CompletableFuture<TransportResult> queueAction(RestAction<?> action) {
        CompletableFuture<TransportResult> future = new CompletableFuture<>();
        AtomicBoolean completed = new AtomicBoolean(false);
        action.queue(
                ignored -> completeOnce(future, completed, TransportResult.success()),
                error -> completeOnce(future, completed, classifyError(error)));
        return future;
    }

    private static void completeOnce(
            CompletableFuture<TransportResult> future,
            AtomicBoolean completed,
            TransportResult result) {
        if (completed.compareAndSet(false, true)) {
            future.complete(result);
        }
    }

    /**
     * Classifies a transport error into a {@link TransportResult}, distinguishing
     * {@code 10062}, {@code 10008}, rate limiting, permission/access failures, network
     * failures, and genuinely ambiguous outcomes. A {@code Throwable} thrown from a JDA
     * callback itself is always treated as an internal bridging failure and never as a
     * Discord response.
     */
    static TransportResult classifyError(Throwable error) {
        if (error instanceof ErrorResponseException ere) {
            int code = ere.getErrorCode();
            int httpCode = ere.getResponse() != null ? ere.getResponse().code : -1;
            if (code == ErrorResponse.UNKNOWN_MESSAGE.getCode()) {
                return TransportResult.unknownMessage(
                        "Discord 10008 Unknown Message: " + ere.getMeaning(), ere);
            }
            if (code == ErrorResponse.UNKNOWN_INTERACTION.getCode()) {
                return TransportResult.unknownInteraction(
                        "Discord 10062 Unknown Interaction: " + ere.getMeaning(), ere);
            }
            if (isRateLimitError(code, httpCode)) {
                return TransportResult.rateLimited(
                        "Discord rate limit (HTTP " + httpCode + ", code " + code + "): " + ere.getMeaning(),
                        ere);
            }
            if (isAccessError(code, httpCode)) {
                return TransportResult.permissionDenied(
                        "Discord access failure (HTTP " + httpCode + ", code " + code + "): " + ere.getMeaning(),
                        ere);
            }
            if (httpCode >= 400 && httpCode < 500) {
                return TransportResult.definitiveError(
                        "Discord API error (HTTP " + httpCode + ", code " + code + "): " + ere.getMeaning(),
                        ere);
            }
            if (httpCode >= 500 || httpCode < 0) {
                // A 5xx or an unparseable response leaves Discord's state unknown.
                return TransportResult.ambiguousFailure(
                        "Discord server error (HTTP " + httpCode + ", code " + code + "): " + ere.getMeaning(),
                        ere);
            }
            return TransportResult.ambiguousFailure(
                    "Unclassifiable Discord response (HTTP " + httpCode + ", code " + code + "): " + ere.getMeaning(),
                    ere);
        }
        if (error instanceof PermissionException pe) {
            return TransportResult.permissionDenied(
                    "Discord permission failure: " + pe.getMessage(), pe);
        }
        if (error instanceof RateLimitedException rle) {
            return TransportResult.rateLimited(
                    "Discord rate limit: " + rle.getMessage() + " (retry after "
                            + Math.max(0L, rle.getRetryAfter()) + "ms)",
                    rle);
        }
        if (isNetworkError(error)) {
            return TransportResult.networkFailure(
                    "Transport failure: " + describe(error), error);
        }
        // Any other exception (including a bug or contract violation in a JDA callback) is
        // a Core internal error, not a Discord response and not evidence of delivery.
        return TransportResult.networkFailure(
                "Transport failure: " + describe(error), error);
    }

    private static boolean isRateLimitError(int code, int httpCode) {
        return httpCode == 429
                || code == ErrorResponse.SERVICE_RESOURCE_RATE_LIMIT.getCode()
                || code == ErrorResponse.SLOWMODE_RATE_LIMIT.getCode()
                || code == ErrorResponse.ANNOUNCEMENT_RATE_LIMIT.getCode()
                || code == ErrorResponse.CHANNEL_WRITE_RATE_LIMIT.getCode()
                || code == ErrorResponse.GUILD_WRITE_RATE_LIMIT.getCode();
    }

    private static boolean isAccessError(int code, int httpCode) {
        return httpCode == 403
                || code == ErrorResponse.MISSING_PERMISSIONS.getCode()
                || code == ErrorResponse.MISSING_ACCESS.getCode()
                || code == ErrorResponse.NOT_AUTHORIZED_PERFORM_ACTION.getCode()
                || code == ErrorResponse.BOTS_NOT_ALLOWED.getCode()
                || code == ErrorResponse.ONLY_BOTS_ALLOWED.getCode();
    }

    private static boolean isNetworkError(Throwable error) {
        return error instanceof java.io.IOException
                || error instanceof java.util.concurrent.CancellationException
                || error instanceof java.net.SocketException
                || error instanceof java.net.SocketTimeoutException
                || error instanceof java.net.UnknownHostException
                || error instanceof java.nio.channels.ClosedChannelException;
    }

    private static String describe(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        return error.getClass().getSimpleName()
                + (error.getMessage() != null ? ": " + error.getMessage() : "");
    }
}
