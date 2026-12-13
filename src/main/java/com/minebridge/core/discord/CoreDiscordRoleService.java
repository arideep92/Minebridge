package com.minebridge.core.discord;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.discord.DiscordOperationResult;
import com.minebridge.api.discord.DiscordRoleService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.UserSnowflake;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * {@link DiscordRoleService} backed by {@code MineBridge-Core}'s active {@link JDA} client.
 */
public final class CoreDiscordRoleService implements DiscordRoleService {
    private static final long OPERATION_TIMEOUT_SECONDS = 10L;

    private final Supplier<JDA> jdaSupplier;
    private final Supplier<IntegrationMode> modeSupplier;

    public CoreDiscordRoleService(
            Supplier<JDA> jdaSupplier,
            Supplier<IntegrationMode> modeSupplier) {
        this.jdaSupplier = Objects.requireNonNull(jdaSupplier, "jdaSupplier must not be null");
        this.modeSupplier = Objects.requireNonNull(modeSupplier, "modeSupplier must not be null");
    }

    @Override
    public CompletableFuture<DiscordOperationResult> grantRole(long guildId, long roleId, long userId) {
        return modifyRole(true, guildId, roleId, userId);
    }

    @Override
    public CompletableFuture<DiscordOperationResult> removeRole(long guildId, long roleId, long userId) {
        return modifyRole(false, guildId, roleId, userId);
    }

    private CompletableFuture<DiscordOperationResult> modifyRole(
            boolean grant, long guildId, long roleId, long userId) {
        if (modeSupplier.get() == IntegrationMode.WEBHOOK) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.unavailable("Role management is unavailable in WEBHOOK mode"));
        }
        JDA jda = jdaSupplier.get();
        if (jda == null || jda.getStatus() != JDA.Status.CONNECTED) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.unavailable("Discord gateway is not connected"));
        }
        if (guildId <= 0L || roleId <= 0L || userId <= 0L) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.notFound("Invalid guild, role, or user snowflake"));
        }
        Guild guild = jda.getGuildById(guildId);
        if (guild == null) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.notFound("Guild not found"));
        }
        Role role = guild.getRoleById(roleId);
        if (role == null) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.notFound("Role not found"));
        }
        Member self = guild.getSelfMember();
        if (!self.hasPermission(Permission.MANAGE_ROLES)) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.permissionDenied("Bot lacks MANAGE_ROLES permission"));
        }
        if (!self.canInteract(role)) {
            return CompletableFuture.completedFuture(
                    DiscordOperationResult.permissionDenied("Role hierarchy prevents managing target role"));
        }
        UserSnowflake target = UserSnowflake.fromId(userId);
        CompletableFuture<Void> action = grant
                ? guild.addRoleToMember(target, role).submit()
                : guild.removeRoleFromMember(target, role).submit();
        return action
                .orTimeout(OPERATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .handle((ignored, failure) -> failure == null
                        ? DiscordOperationResult.success()
                        : CoreDiscordExceptionMapper.map(failure));
    }
}
