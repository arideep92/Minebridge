package com.minebridge.core.discord;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.discord.DiscordDirectMessageService;
import com.minebridge.api.discord.DiscordOperationResult;
import net.dv8tion.jda.api.JDA;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * {@link DiscordDirectMessageService} backed by {@code MineBridge-Core}'s active {@link JDA} client.
 */
public final class CoreDiscordDirectMessageService implements DiscordDirectMessageService {
    private static final long OPERATION_TIMEOUT_SECONDS = 10L;

    private final Supplier<JDA> jdaSupplier;
    private final Supplier<IntegrationMode> modeSupplier;

    public CoreDiscordDirectMessageService(
            Supplier<JDA> jdaSupplier,
            Supplier<IntegrationMode> modeSupplier) {
        this.jdaSupplier = Objects.requireNonNull(jdaSupplier, "jdaSupplier must not be null");
        this.modeSupplier = Objects.requireNonNull(modeSupplier, "modeSupplier must not be null");
    }

    @Override
    public CompletableFuture<DiscordOperationResult> sendDirectMessage(long userId, String content) {
        if (content == null || content.isBlank()) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.failed("Direct message content must not be blank"));
        }
        if (modeSupplier.get() == IntegrationMode.WEBHOOK) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.unavailable("Direct messages are unavailable in WEBHOOK mode"));
        }
        JDA jda = jdaSupplier.get();
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.unavailable("Discord gateway is not connected"));
        }
        if (userId <= 0L) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.notFound("Invalid user snowflake"));
        }
        return jda.openPrivateChannelById(userId)
                .flatMap(channel -> channel.sendMessage(content))
                .submit()
                .orTimeout(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .handle((ignored, failure) -> failure == null
                        ? DiscordOperationResult.success()
                        : CoreDiscordExceptionMapper.map(failure));
    }
}
