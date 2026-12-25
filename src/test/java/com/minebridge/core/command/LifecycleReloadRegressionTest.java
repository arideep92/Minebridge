package com.minebridge.core.command;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.component.ButtonDefinition;
import com.minebridge.api.component.ComponentRouteMatch;
import com.minebridge.api.discord.DiscordGuildBanEvent;
import com.minebridge.api.discord.DiscordOperationStatus;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.config.ConfigManager;
import com.minebridge.core.command.dispatch.InteractionDispatcher;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.sync.SyncOutcome;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.LuckPermsHook;
import com.minebridge.lifecycle.LifecycleManager;
import net.dv8tion.jda.api.JDA;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStreamReader;
import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LifecycleReloadRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    void modeTransitionsDeliverAccurateModesInOrderAndClearStaleJda() throws Exception {
        ConfigManager configManager = new ConfigManager((org.bukkit.plugin.Plugin) null);
        ConfigManager.Candidate botCandidate = candidate(
                "BOT", "synthetic-token", "123456789012345678", null);
        ConfigManager.Candidate webhookCandidate = candidate(
                "WEBHOOK", null, null, "https://discord.com/api/webhooks/123456789012345678/synthetic-secret-token");
        AtomicReference<ConfigManager.Candidate> nextCandidate = new AtomicReference<>(botCandidate);

        List<String> events = Collections.synchronizedList(new ArrayList<>());
        List<IntegrationMode> observedReloadModes = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger enableCount = new AtomicInteger();
        AtomicInteger reloadCount = new AtomicInteger();
        AtomicInteger disableCount = new AtomicInteger();
        AtomicReference<MineBridgeExtensionContext> latestContext = new AtomicReference<>();

        CommandSubsystem subsystem = new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.valueOf(configManager.currentSettings().mode().name()),
                tempDir.resolve("extensions"),
                Logger.getLogger("LifecycleTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                0L,
                System::nanoTime);

        ExtensionDescriptor desc = ExtensionDescriptor.builder()
                .id("mode-ext")
                .name("Mode Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();

        MineBridgeExtension ext = new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                latestContext.set(context);
                enableCount.incrementAndGet();
                events.add("enable:" + context.getApi().getIntegrationMode());
            }

            @Override
            public void onExtensionReload(MineBridgeExtensionContext context) {
                latestContext.set(context);
                reloadCount.incrementAndGet();
                IntegrationMode mode = context.getApi().getIntegrationMode();
                observedReloadModes.add(mode);
                events.add("reload:" + mode);
            }

            @Override
            public void onExtensionDisable() {
                disableCount.incrementAndGet();
                events.add("disable");
            }
        };

        subsystem.getBootstrap().register(desc, ext,
                MineBridgeCapability.SLASH_COMMANDS,
                MineBridgeCapability.INTERACTIVE_COMPONENTS,
                MineBridgeCapability.ROLE_MANAGEMENT,
                MineBridgeCapability.GUILD_MODERATION);

        JDA connectedJda = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(), new Class<?>[]{JDA.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getStatus" -> JDA.Status.CONNECTED;
                    case "getGuilds" -> List.of();
                    default -> null;
                });

        LifecycleManager lifecycle = new LifecycleManager(
                null,
                configManager,
                nextCandidate::get,
                new LuckPermsHook(null),
                cfg -> new DiscordService(null, cfg, s -> connectedJda, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, null, msg -> {}, msg -> {}, null),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);

        lifecycle.setCommandSubsystem(subsystem);
        lifecycle.start();
        subsystem.enableExtensions();
        subsystem.onJdaReadyWithGuildIds(java.util.Set.of(1L));
        subsystem.onJdaReady(connectedJda);

        assertEquals(1, enableCount.get());
        assertEquals(0, reloadCount.get());

        // 1. BOT -> BOT
        lifecycle.reload(res -> {});
        assertEquals(List.of(IntegrationMode.BOT), observedReloadModes);

        // 2. BOT -> WEBHOOK
        nextCandidate.set(webhookCandidate);
        AtomicBoolean botToWebhookOk = new AtomicBoolean();
        lifecycle.reload(res -> botToWebhookOk.set(res != null && res.successful()));
        assertTrue(botToWebhookOk.get());
        assertEquals(List.of(IntegrationMode.BOT, IntegrationMode.WEBHOOK), observedReloadModes);
        assertEquals(DiscordOperationStatus.UNAVAILABLE,
                latestContext.get().getRoleService().grantRole(1L, 2L, 3L).get(5, TimeUnit.SECONDS).status());

        // 3. WEBHOOK -> WEBHOOK
        lifecycle.reload(res -> {});
        assertEquals(List.of(IntegrationMode.BOT, IntegrationMode.WEBHOOK, IntegrationMode.WEBHOOK),
                observedReloadModes);

        // 4. WEBHOOK -> BOT
        nextCandidate.set(botCandidate);
        lifecycle.reload(res -> {});
        assertEquals(List.of(
                        IntegrationMode.BOT,
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.BOT),
                observedReloadModes);
        assertEquals(1, enableCount.get());
        assertEquals(4, reloadCount.get());

        // 4b. Invalid candidate must NOT invoke onExtensionReload and must preserve BOT mode
        nextCandidate.set(new ConfigManager.Candidate(null, List.of("invalid test config")));
        AtomicBoolean invalidOk = new AtomicBoolean(true);
        lifecycle.reload(res -> invalidOk.set(res != null && res.successful()));
        assertFalse(invalidOk.get());
        assertEquals(4, reloadCount.get());
        assertEquals(IntegrationMode.BOT, latestContext.get().getApi().getIntegrationMode());

        // 4c. BOT -> HYBRID -> BOT -> WEBHOOK -> HYBRID
        ConfigManager.Candidate hybridCandidate = candidate(
                "HYBRID", "synthetic-token", "123456789012345678",
                "https://discord.com/api/webhooks/123456789012345678/synthetic-secret-token");
        nextCandidate.set(hybridCandidate);
        lifecycle.reload(res -> {});
        nextCandidate.set(botCandidate);
        lifecycle.reload(res -> {});
        nextCandidate.set(hybridCandidate);
        lifecycle.reload(res -> {});
        nextCandidate.set(webhookCandidate);
        lifecycle.reload(res -> {});
        nextCandidate.set(hybridCandidate);
        lifecycle.reload(res -> {});
        assertEquals(List.of(
                        IntegrationMode.BOT,
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.BOT,
                        IntegrationMode.HYBRID,
                        IntegrationMode.BOT,
                        IntegrationMode.HYBRID,
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.HYBRID),
                observedReloadModes);
        assertEquals(9, reloadCount.get());

        // 5. Shutdown invokes disable once; subsequent reload is rejected without callback
        lifecycle.shutdown();
        assertEquals(1, disableCount.get());
        AtomicBoolean postShutdownOk = new AtomicBoolean(true);
        lifecycle.reload(res -> postShutdownOk.set(res != null && res.successful()));
        assertFalse(postShutdownOk.get());
        assertEquals(9, reloadCount.get());
    }

    @Test
    void shutdownDuringActiveExtensionReloadNeverResurrectsDispatchGate() throws Exception {
        CommandSubsystem subsystem = new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.BOT,
                tempDir.resolve("ext-shutdown-race"),
                Logger.getLogger("ShutdownRaceTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                0L,
                System::nanoTime);

        CountDownLatch inReload = new CountDownLatch(1);
        CountDownLatch proceedReload = new CountDownLatch(1);
        ExtensionDescriptor desc = ExtensionDescriptor.builder()
                .id("race-ext")
                .name("Race Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();
        subsystem.getBootstrap().register(desc, new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {}
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {
                inReload.countDown();
                try {
                    proceedReload.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
            }
            @Override public void onExtensionDisable() {}
        });
        subsystem.enableExtensions();

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            CompletableFuture<Void> reloadFuture =
                    CompletableFuture.runAsync(subsystem::reloadExtensions, pool);
            assertTrue(inReload.await(5, TimeUnit.SECONDS));

            subsystem.shutdown(() -> {});
            proceedReload.countDown();
            reloadFuture.get(5, TimeUnit.SECONDS);

            assertEquals(
                    com.minebridge.core.command.dispatch.ExtensionDispatchGate.LifecycleState.DISABLED,
                    subsystem.getDispatcher().getOrCreateGate("race-ext").getState());
        } finally {
            proceedReload.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void failedReloadRollsBackCommandsComponentsGuildEventsAndGateGeneration() throws Exception {
        CommandSubsystem subsystem = new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.BOT,
                tempDir.resolve("ext-rollback"),
                Logger.getLogger("RollbackTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                0L,
                System::nanoTime);

        AtomicInteger v1Calls = new AtomicInteger();
        AtomicInteger v1ButtonCalls = new AtomicInteger();
        AtomicInteger v1BanCalls = new AtomicInteger();
        CountDownLatch v1BanLatch = new CountDownLatch(1);
        AtomicInteger v2BanCalls = new AtomicInteger();
        AtomicBoolean failReload = new AtomicBoolean(true);

        ExtensionDescriptor desc = ExtensionDescriptor.builder()
                .id("rollback-ext")
                .name("Rollback Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();

        Consumer<DiscordGuildBanEvent> v1BanListener = e -> {
            v1BanCalls.incrementAndGet();
            v1BanLatch.countDown();
        };
        Consumer<DiscordGuildBanEvent> v2BanListener = e -> v2BanCalls.incrementAndGet();

        MineBridgeExtension ext = new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                context.getSlashCommands().register(SlashCommandDefinition.builder()
                        .name("link")
                        .description("v1")
                        .scope(CommandScope.global())
                        .handler(ctx -> {
                            v1Calls.incrementAndGet();
                            return ctx.getResponder().reply(CommandReply.text("v1"), ResponseVisibility.EPHEMERAL);
                        })
                        .build());
                context.getComponents().registerButton("btn-v1", ComponentRouteMatch.EXACT, ctx -> {
                    v1ButtonCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(null);
                });
                context.getGuildEvents().registerBanListener(v1BanListener);
            }

            @Override
            public void onExtensionReload(MineBridgeExtensionContext context) {
                context.getSlashCommands().registerAll(List.of(SlashCommandDefinition.builder()
                        .name("link2")
                        .description("v2")
                        .scope(CommandScope.global())
                        .handler(ctx -> CompletableFuture.completedFuture(null))
                        .build()));
                context.getGuildEvents().registerBanListener(v2BanListener);
                if (failReload.get()) {
                    throw new IllegalStateException("simulated reload failure");
                }
            }

            @Override
            public void onExtensionDisable() {}
        };

        subsystem.getBootstrap().register(desc, ext,
                MineBridgeCapability.SLASH_COMMANDS,
                MineBridgeCapability.INTERACTIVE_COMPONENTS,
                MineBridgeCapability.GUILD_MODERATION);
        subsystem.enableExtensions();

        // Reload fails -> must roll back commands, components, guild listeners, and gate generation!
        subsystem.reloadExtensions();

        // Verify v1 slash route still matches gate generation and executes
        var route = subsystem.getRouter().resolveSlash(ScopeKey.global(), "link", null, null);
        assertTrue(route.isPresent());
        var admission = subsystem.getDispatcher().getOrCreateGate("rollback-ext")
                .tryAdmit(false, route.get().generation());
        assertTrue(admission.admitted(), "Gate generation must match rolled-back route generation");
        admission.permit().release();

        // Verify v1 component route still matches gate generation
        var compRoute = subsystem.getComponentRouter().resolveButton("rollback-ext", "btn-v1");
        assertTrue(compRoute.isPresent());
        var compAdmission = subsystem.getDispatcher().getOrCreateGate("rollback-ext")
                .tryAdmit(false, compRoute.get().generation());
        assertTrue(compAdmission.admitted(), "Gate generation must match rolled-back component generation");
        compAdmission.permit().release();

        // Verify v1 ban listener remains active and v2 ban listener was rolled back
        subsystem.getGuildEventHub().dispatchBan(100L, 200L, Instant.now());
        assertTrue(v1BanLatch.await(2, TimeUnit.SECONDS));
        assertEquals(1, v1BanCalls.get());
        assertEquals(0, v2BanCalls.get());

        subsystem.shutdown(() -> {});
    }

    @Test
    void concurrentReloadsSerializeSafelyWithoutDuplicateCallbacks() throws Exception {
        ConfigManager configManager = new ConfigManager((org.bukkit.plugin.Plugin) null);
        ConfigManager.Candidate webhookCandidate = candidate(
                "WEBHOOK", null, null, "https://discord.com/api/webhooks/123456789012345678/synthetic-secret-token");
        AtomicInteger reloadCount = new AtomicInteger();

        CommandSubsystem subsystem = new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.WEBHOOK,
                tempDir.resolve("ext-concurrent"),
                Logger.getLogger("ConcurrentTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                0L,
                System::nanoTime);

        ExtensionDescriptor desc = ExtensionDescriptor.builder()
                .id("concurrent-ext")
                .name("Concurrent Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();
        subsystem.getBootstrap().register(desc, new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {}
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {
                reloadCount.incrementAndGet();
            }
            @Override public void onExtensionDisable() {}
        });

        LifecycleManager lifecycle = new LifecycleManager(
                null,
                configManager,
                () -> webhookCandidate,
                new LuckPermsHook(null),
                cfg -> new DiscordService(null, cfg, s -> null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, null, msg -> {}, msg -> {}, null),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);
        lifecycle.setCommandSubsystem(subsystem);
        lifecycle.start();
        subsystem.enableExtensions();

        int threads = 5;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<CompletableFuture<Boolean>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {}
                    AtomicBoolean ok = new AtomicBoolean();
                    lifecycle.reload(res -> ok.set(res != null && res.successful()));
                    return ok.get();
                }, pool));
            }
            start.countDown();
            for (CompletableFuture<Boolean> f : futures) {
                assertTrue(f.get(5, TimeUnit.SECONDS));
            }
            assertEquals(threads, reloadCount.get());
        } finally {
            pool.shutdownNow();
            lifecycle.shutdown();
        }
    }

    private ConfigManager.Candidate candidate(
            String mode, String token, String channelId, String webhookUrl) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = getClass().getResourceAsStream("/config.yml")) {
            if (stream != null) {
                YamlConfiguration defaults = new YamlConfiguration();
                defaults.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
                yaml.setDefaults(defaults);
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("discord:\n  mode: ").append(mode).append('\n');
        if (token != null) {
            sb.append("  bot-token: \"").append(token).append("\"\n");
        }
        if (channelId != null) {
            sb.append("  channel-id: \"").append(channelId).append("\"\n");
        }
        if (webhookUrl != null) {
            sb.append("  webhook:\n    url: \"").append(webhookUrl).append("\"\n");
        }
        sb.append("server:\n  name: \"TestServer\"\nstartup:\n  banner: false\n");
        yaml.load(new StringReader(sb.toString()));
        return new ConfigManager((org.bukkit.plugin.Plugin) null).candidateFrom(yaml, null);
    }
}
