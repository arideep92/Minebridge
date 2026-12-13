package com.minebridge.core.discord;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.discord.DiscordGuildBanEvent;
import com.minebridge.api.discord.DiscordGuildEventRegistrar;
import com.minebridge.api.discord.DiscordGuildUnbanEvent;
import com.minebridge.api.discord.DiscordOperationResult;
import com.minebridge.api.discord.DiscordOperationStatus;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreDiscordServicesTest {

    @Test
    void roleAndDmServicesReturnUnavailableInWebhookOrDisconnectedState() throws Exception {
        CoreDiscordRoleService webhookRoles =
                new CoreDiscordRoleService(() -> null, () -> IntegrationMode.WEBHOOK);
        DiscordOperationResult r1 = webhookRoles.grantRole(1L, 2L, 3L).get(5, TimeUnit.SECONDS);
        assertEquals(DiscordOperationStatus.UNAVAILABLE, r1.status());

        CoreDiscordRoleService disconnectedRoles =
                new CoreDiscordRoleService(() -> null, () -> IntegrationMode.BOT);
        DiscordOperationResult r2 = disconnectedRoles.removeRole(1L, 2L, 3L).get(5, TimeUnit.SECONDS);
        assertEquals(DiscordOperationStatus.UNAVAILABLE, r2.status());

        CoreDiscordDirectMessageService webhookDm =
                new CoreDiscordDirectMessageService(() -> null, () -> IntegrationMode.WEBHOOK);
        DiscordOperationResult r3 = webhookDm.sendDirectMessage(3L, "hi").get(5, TimeUnit.SECONDS);
        assertEquals(DiscordOperationStatus.UNAVAILABLE, r3.status());
    }

    @Test
    void roleServiceValidatesMissingGuildRolePermissionHierarchyAndSuccess() throws Exception {
        JDA noGuildJda = proxyJda(JDA.Status.CONNECTED, null, null);
        CoreDiscordRoleService missingGuildSvc =
                new CoreDiscordRoleService(() -> noGuildJda, () -> IntegrationMode.BOT);
        assertEquals(DiscordOperationStatus.NOT_FOUND,
                missingGuildSvc.grantRole(10L, 20L, 30L).get(5, TimeUnit.SECONDS).status());

        Role role = proxyRole();
        Member noPermSelf = proxySelfMember(false, true);
        Guild noPermGuild = proxyGuild(role, noPermSelf, CompletableFuture.completedFuture(null));
        JDA noPermJda = proxyJda(JDA.Status.CONNECTED, noPermGuild, null);
        assertEquals(DiscordOperationStatus.PERMISSION_DENIED,
                new CoreDiscordRoleService(() -> noPermJda, () -> IntegrationMode.BOT)
                        .grantRole(10L, 20L, 30L).get(5, TimeUnit.SECONDS).status());

        Member lowHierarchySelf = proxySelfMember(true, false);
        Guild lowHierarchyGuild = proxyGuild(role, lowHierarchySelf, CompletableFuture.completedFuture(null));
        JDA lowHierarchyJda = proxyJda(JDA.Status.CONNECTED, lowHierarchyGuild, null);
        assertEquals(DiscordOperationStatus.PERMISSION_DENIED,
                new CoreDiscordRoleService(() -> lowHierarchyJda, () -> IntegrationMode.BOT)
                        .grantRole(10L, 20L, 30L).get(5, TimeUnit.SECONDS).status());

        Member okSelf = proxySelfMember(true, true);
        Guild okGuild = proxyGuild(role, okSelf, CompletableFuture.completedFuture(null));
        JDA okJda = proxyJda(JDA.Status.CONNECTED, okGuild, null);
        assertTrue(new CoreDiscordRoleService(() -> okJda, () -> IntegrationMode.BOT)
                .grantRole(10L, 20L, 30L).get(5, TimeUnit.SECONDS).isSuccess());
    }

    @Test
    void exceptionMapperDistinguishesPermissionRateLimitedTimeoutAndFailed() {
        assertEquals(DiscordOperationStatus.PERMISSION_DENIED,
                CoreDiscordExceptionMapper.map(new net.dv8tion.jda.api.exceptions.PermissionException("missing")).status());

        RateLimitedException rateLimited = new RateLimitedException("/users/@me/channels", 1000L);
        assertEquals(DiscordOperationStatus.RATE_LIMITED,
                CoreDiscordExceptionMapper.map(rateLimited).status());

        assertEquals(DiscordOperationStatus.FAILED,
                CoreDiscordExceptionMapper.map(new java.util.concurrent.TimeoutException("timed out")).status());
    }

    @Test
    void guildEventHubDeduplicatesEventsAndRespectsGatesAndShutdown() {
        ExtensionDispatchGate gate = new ExtensionDispatchGate("linkedplayer");
        gate.enable(1L);
        CoreGuildEventHub hub = new CoreGuildEventHub(
                Runnable::run,
                ext -> "linkedplayer".equals(ext) ? gate : null,
                Logger.getLogger("test"));

        DiscordGuildEventRegistrar registrar = hub.createRegistrar("linkedplayer");
        List<DiscordGuildBanEvent> bans = new ArrayList<>();
        List<DiscordGuildUnbanEvent> unbans = new ArrayList<>();
        registrar.registerBanListener(bans::add);
        registrar.registerUnbanListener(unbans::add);

        Instant now = Instant.now();
        hub.dispatchBan(100L, 200L, now);
        hub.dispatchBan(100L, 200L, now.plusMillis(100)); // duplicate suppressed
        assertEquals(1, bans.size());

        hub.dispatchUnban(100L, 200L, now);
        assertEquals(1, unbans.size());

        gate.markDisabled();
        hub.dispatchBan(100L, 201L, now);
        assertEquals(1, bans.size());

        hub.shutdown();
        gate.enable(2L);
        hub.dispatchBan(100L, 202L, now);
        assertEquals(1, bans.size());
    }

    private static JDA proxyJda(
            JDA.Status status,
            Guild guild,
            CacheRestAction<PrivateChannel> dmAction) {
        return (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(),
                new Class<?>[] { JDA.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getStatus" -> status;
                    case "getGuildById" -> guild;
                    case "openPrivateChannelById" -> dmAction;
                    default -> null;
                });
    }

    @SuppressWarnings("unchecked")
    private static Guild proxyGuild(Role role, Member self, CompletableFuture<Void> actionFuture) {
        AuditableRestAction<Void> action = (AuditableRestAction<Void>) Proxy.newProxyInstance(
                AuditableRestAction.class.getClassLoader(),
                new Class<?>[] { AuditableRestAction.class },
                (proxy, method, args) -> "submit".equals(method.getName()) ? actionFuture : null);
        return (Guild) Proxy.newProxyInstance(
                Guild.class.getClassLoader(),
                new Class<?>[] { Guild.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "getRoleById" -> role;
                    case "getSelfMember" -> self;
                    case "addRoleToMember", "removeRoleFromMember" -> action;
                    default -> null;
                });
    }

    private static Role proxyRole() {
        return (Role) Proxy.newProxyInstance(
                Role.class.getClassLoader(),
                new Class<?>[] { Role.class },
                (proxy, method, args) -> null);
    }

    private static Member proxySelfMember(boolean hasManageRoles, boolean canInteract) {
        return (Member) Proxy.newProxyInstance(
                Member.class.getClassLoader(),
                new Class<?>[] { Member.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> hasManageRoles && args != null && args.length == 1
                            && args[0] instanceof Permission[] perms && perms.length == 1
                            && Permission.MANAGE_ROLES.equals(perms[0]);
                    case "canInteract" -> canInteract;
                    default -> false;
                });
    }
}
