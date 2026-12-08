package com.minebridge.core.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordGuild;
import com.minebridge.api.command.DiscordLocale;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.FocusedOptionValue;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.config.ConfigManager;
import com.minebridge.core.command.dispatch.CoreAutocompleteResponder;
import com.minebridge.core.command.dispatch.CoreInteractionResponder;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.dispatch.InteractionDispatcher;
import com.minebridge.core.command.dispatch.InteractionTransport;
import com.minebridge.core.command.resilience.ExtensionHealthMonitor;
import com.minebridge.core.command.sync.DiscordCommandSyncAdapter;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.sync.ScopeSyncCoordinator;
import com.minebridge.core.command.sync.SyncOutcome;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.LuckPermsHook;
import com.minebridge.lifecycle.LifecycleManager;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildUnavailableEvent;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.requests.restaction.interactions.AutoCompleteCallbackAction;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandSubsystemIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void fullLifecycleStartupSyncDispatchReloadRecoveryAndShutdownWithStraggler() throws Exception {
        Map<ScopeKey, List<SlashCommandDefinition>> syncedByScope = new ConcurrentHashMap<>();
        AtomicInteger syncCount = new AtomicInteger();
        CountDownLatch globalSynced = new CountDownLatch(1);
        DiscordCommandSyncAdapter fakeSyncAdapter = (scope, commands) -> {
            syncCount.incrementAndGet();
            syncedByScope.put(scope, List.copyOf(commands));
            if (scope.equals(ScopeKey.global())) {
                globalSynced.countDown();
            }
            return CompletableFuture.completedFuture(SyncOutcome.success());
        };

        List<String> infoLogs = Collections.synchronizedList(new ArrayList<>());
        List<String> warnLogs = Collections.synchronizedList(new ArrayList<>());
        List<String> errorLogs = Collections.synchronizedList(new ArrayList<>());

        CommandSubsystem subsystem = new CommandSubsystem(
                "1.5.0",
                () -> IntegrationMode.BOT,
                tempDir.resolve("extensions"),
                Logger.getLogger("MineBridgeTest"),
                infoLogs::add,
                warnLogs::add,
                errorLogs::add,
                fakeSyncAdapter,
                0L,
                System::nanoTime);

        // 1. Bootstrap registration during plugin load phase
        assertTrue(subsystem.getBootstrap().isOpen());
        AtomicBoolean v2Enabled = new AtomicBoolean(false);
        AtomicBoolean disabledCalled = new AtomicBoolean(false);
        CompletableFuture<Void> slowStraggler = new CompletableFuture<>();
        CountDownLatch stragglerStarted = new CountDownLatch(1);
        AtomicInteger autocompleteCalls = new AtomicInteger();

        ExtensionDescriptor goodDesc = ExtensionDescriptor.builder()
                .id("sample-ext")
                .name("Sample Extension")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();

        MineBridgeExtension goodExt = new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                assertSame(subsystem.getApi(), context.getApi());
                assertEquals(goodDesc, context.getDescriptor());
                SlashCommandRegistrar registrar = context.getSlashCommands();
                registrar.register(SlashCommandDefinition.builder()
                        .name("ping")
                        .description("Ping v1")
                        .scope(CommandScope.global())
                        .options(List.of(CommandOption.builder()
                                .type(CommandOptionType.INTEGER)
                                .name("count")
                                .description("Count")
                                .autocomplete(true)
                                .autocompleteHandler(acCtx -> {
                                    autocompleteCalls.incrementAndGet();
                                    return acCtx.getResponder().respond(
                                            List.of(CommandChoice.ofInteger("Ten", 10L)));
                                })
                                .build()))
                        .handler(ctx -> ctx.getResponder().reply(
                                CommandReply.text("pong-v1"), ResponseVisibility.PUBLIC).thenApply(v -> null))
                        .build());
                registrar.register(SlashCommandDefinition.builder()
                        .name("slow")
                        .description("Slow straggler")
                        .scope(CommandScope.global())
                        .handler(ctx -> {
                            stragglerStarted.countDown();
                            return slowStraggler;
                        })
                        .build());
            }

            @Override
            public void onExtensionReload(MineBridgeExtensionContext context) {
                v2Enabled.set(true);
                context.getSlashCommands().registerAll(List.of(
                        SlashCommandDefinition.builder()
                                .name("ping")
                                .description("Ping v2")
                                .scope(CommandScope.global())
                                .handler(ctx -> ctx.getResponder().reply(
                                        CommandReply.text("pong-v2"), ResponseVisibility.PUBLIC).thenApply(v -> null))
                                .build()));
            }

            @Override
            public void onExtensionDisable() {
                disabledCalled.set(true);
            }
        };

        // Faulty extension must fail isolated without stopping goodExt
        ExtensionDescriptor badDesc = ExtensionDescriptor.builder()
                .id("broken-ext")
                .name("Broken Extension")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();
        MineBridgeExtension badExt = new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {
                throw new IllegalStateException("boom on enable");
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        };

        subsystem.getBootstrap().register(goodDesc, goodExt, MineBridgeCapability.SLASH_COMMANDS);
        subsystem.getBootstrap().register(badDesc, badExt, MineBridgeCapability.SLASH_COMMANDS);

        // Wire into LifecycleManager with a fake DiscordService
        AtomicBoolean discordStopped = new AtomicBoolean(false);
        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = getClass().getResourceAsStream("/config.yml")) {
            if (stream != null) {
                YamlConfiguration defaults = new YamlConfiguration();
                defaults.load(new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));
                yaml.setDefaults(defaults);
            }
        }
        yaml.load(new StringReader(
                "discord:\n"
                        + "  mode: BOT\n"
                        + "  bot-token: \"synthetic-test-bot-token-12345\"\n"
                        + "  channel-id: \"123456789012345678\"\n"
                        + "server:\n"
                        + "  name: \"TestServer\"\n"
                        + "startup:\n"
                        + "  banner: false\n"));
        ConfigManager.Candidate validCandidate =
                new ConfigManager((org.bukkit.plugin.Plugin) null).candidateFrom(yaml, null);
        assertTrue(validCandidate.valid());

        JDA shutdownSpyJda = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(), new Class<?>[]{JDA.class}, (p, m, a) -> {
                    if ("shutdownNow".equals(m.getName())) {
                        discordStopped.set(true);
                    }
                    return null;
                });

        LifecycleManager lifecycle = new LifecycleManager(
                null,
                () -> validCandidate,
                new LuckPermsHook(null),
                cfg -> new DiscordService(null, cfg, s -> shutdownSpyJda, infoLogs::add, warnLogs::add),
                cfg -> new WebhookService(cfg, null, infoLogs::add, warnLogs::add, null),
                Runnable::run,
                () -> {},
                () -> {},
                infoLogs::add,
                warnLogs::add,
                () -> 100L);
        lifecycle.setCommandSubsystem(subsystem);
        lifecycle.start();

        // 2. Enable extensions -> closes bootstrap, enables goodExt, isolates badExt; sync NOT yet triggered before JDA ready
        subsystem.enableExtensions();
        assertFalse(subsystem.getBootstrap().isOpen());
        assertThrows(IllegalStateException.class, () ->
                subsystem.getBootstrap().register(badDesc, badExt));
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY,
                subsystem.getHealthMonitor().getHealthState("sample-ext"));
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.FAILED,
                subsystem.getHealthMonitor().getHealthState("broken-ext"));
        assertEquals(0, syncCount.get());

        // 3. JDA readiness triggers synchronization for global + connected guilds
        subsystem.onJdaReadyWithGuildIds(Set.of(555L));
        assertTrue(globalSynced.await(2, TimeUnit.SECONDS));
        assertTrue(syncCount.get() >= 1);
        assertTrue(syncedByScope.containsKey(ScopeKey.global()));
        assertTrue(syncedByScope.get(ScopeKey.global()).stream().anyMatch(c -> c.getName().equals("ping")));

        // 4. Slash-command dispatch & observability
        FakeTransport slashTransport = new FakeTransport();
        CountDownLatch replySent = new CountDownLatch(1);
        slashTransport.onInitialReply = replySent::countDown;
        subsystem.getDispatcher().dispatchSlash(createSlashRequest(1001L, "ping", slashTransport));
        assertTrue(replySent.await(2, TimeUnit.SECONDS));
        assertEquals("pong-v1", slashTransport.lastReplyText);

        // 5. Invalid integer autocomplete via DiscordInteractionListener -> empty choices, handler NOT invoked
        AtomicBoolean emptyChoicesQueued = new AtomicBoolean(false);
        CommandAutoCompleteInteractionEvent invalidAcEvent = createInvalidIntAutocompleteEvent(
                1002L, "ping", "count", "9007199254740992", emptyChoicesQueued);
        subsystem.getInteractionListener().onCommandAutoCompleteInteraction(invalidAcEvent);
        assertTrue(emptyChoicesQueued.get());
        assertEquals(0, autocompleteCalls.get());

        // Valid autocomplete dispatch
        FakeTransport acTransport = new FakeTransport();
        CountDownLatch acSent = new CountDownLatch(1);
        acTransport.onAutocomplete = acSent::countDown;
        subsystem.getDispatcher().dispatchAutocomplete(createAutocompleteRequest(1003L, "ping", "count", acTransport));
        assertTrue(acSent.await(2, TimeUnit.SECONDS));
        assertEquals(1, autocompleteCalls.get());

        // 6. Reload extensions via LifecycleManager -> replaces route to pong-v2
        lifecycle.reload(res -> {});
        assertTrue(v2Enabled.get());

        FakeTransport v2Transport = new FakeTransport();
        CountDownLatch v2Sent = new CountDownLatch(1);
        v2Transport.onInitialReply = v2Sent::countDown;
        subsystem.getDispatcher().dispatchSlash(createSlashRequest(1004L, "ping", v2Transport));
        assertTrue(v2Sent.await(2, TimeUnit.SECONDS));
        assertEquals("pong-v2", v2Transport.lastReplyText);

        // 7. Gateway recovery via DiscordRecoveryListener
        JDA jdaProxy = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(), new Class<?>[]{JDA.class}, (p, m, a) -> null);
        Guild guildProxy = (Guild) Proxy.newProxyInstance(
                Guild.class.getClassLoader(), new Class<?>[]{Guild.class},
                (p, m, a) -> "getIdLong".equals(m.getName()) ? 555L : null);
        subsystem.getRecoveryListener().onGuildUnavailable(new GuildUnavailableEvent(jdaProxy, 1L, guildProxy));
        assertEquals(ScopeSyncCoordinator.ScopeSyncState.UNAVAILABLE,
                subsystem.getSyncCoordinator().getScopeStatus(ScopeKey.guild(555L)).getState());
        subsystem.getRecoveryListener().onGuildAvailable(new GuildAvailableEvent(jdaProxy, 2L, guildProxy));
        subsystem.awaitPendingSyncTasks();
        assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                subsystem.getSyncCoordinator().getScopeStatus(ScopeKey.guild(555L)).getState());

        // 8. Start slow straggler on v1/v2? Re-register slow via direct registry? No, dispatch slow before reload or test straggler:
        // Actually slow was removed by registerAll in reload; test shutdown with an admitted gate permit or re-enable!
        ExtensionDispatchGate gate = subsystem.getDispatcher().getOrCreateGate("sample-ext");
        ExtensionDispatchGate.AdmissionResult stragglerPermit = gate.tryAdmit(false, 3L);
        assertTrue(stragglerPermit.admitted());

        lifecycle.shutdown();
        assertTrue(disabledCalled.get());
        assertTrue(discordStopped.get());
        assertEquals(1L, subsystem.getMetrics().getShutdownStragglers());
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DISABLED,
                subsystem.getHealthMonitor().getHealthState("sample-ext"));

        // Late permit release after shutdown succeeds safely
        stragglerPermit.permit().release();
        assertEquals(0, gate.getSlashInFlight());
    }

    @Test
    void recordsDeliveryFailuresWithoutMisclassifyingOrDoubleCountingAsHandlerFailures() throws Exception {
        CommandSubsystem subsystem = new CommandSubsystem(
                "1.5.0",
                () -> IntegrationMode.BOT,
                tempDir.resolve("extensions-delivery"),
                Logger.getLogger("MineBridgeDeliveryTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                0L,
                System::nanoTime);

        ExtensionDescriptor desc = ExtensionDescriptor.builder()
                .id("delivery-ext")
                .name("Delivery Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();

        AtomicReference<Throwable> observedEditError = new AtomicReference<>();
        AtomicReference<Throwable> observedAcError = new AtomicReference<>();
        CountDownLatch replyDone = new CountDownLatch(1);
        CountDownLatch editDone = new CountDownLatch(1);
        CountDownLatch acDone = new CountDownLatch(1);

        MineBridgeExtension ext = new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                SlashCommandRegistrar reg = context.getSlashCommands();
                reg.register(SlashCommandDefinition.builder()
                        .name("failreply")
                        .description("Fail reply")
                        .handler(ctx -> ctx.getResponder()
                                .reply(CommandReply.text("hi"), ResponseVisibility.PUBLIC)
                                .whenComplete((v, err) -> replyDone.countDown()))
                        .build());
                reg.register(SlashCommandDefinition.builder()
                        .name("failedit")
                        .description("Fail edit")
                        .options(List.of(CommandOption.builder()
                                .type(CommandOptionType.INTEGER)
                                .name("q")
                                .description("Q")
                                .autocomplete(true)
                                .autocompleteHandler(acCtx -> acCtx.getResponder()
                                        .respond(List.of(CommandChoice.ofInteger("One", 1L)))
                                        .whenComplete((v, err) -> {
                                            observedAcError.set(err);
                                            acDone.countDown();
                                        }))
                                .build()))
                        .handler(ctx -> ctx.getResponder().deferReply(ResponseVisibility.PUBLIC)
                                .thenCompose(v -> ctx.getResponder().editOriginal(CommandReply.text("edit")))
                                .whenComplete((v, err) -> {
                                    observedEditError.set(err);
                                    editDone.countDown();
                                }))
                        .build());
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        };

        subsystem.getBootstrap().register(desc, ext, MineBridgeCapability.SLASH_COMMANDS);
        subsystem.enableExtensions();

        try {
            // 1. Failed initial slash reply (10062 expired -> no fallback attempt, 1 delivery failure)
            FakeTransport replyFailTransport = new FakeTransport();
            replyFailTransport.nextInitialResult = InteractionTransport.TransportResult.unknownInteraction("expired", null);
            subsystem.getDispatcher().dispatchSlash(createSlashRequest(2001L, "failreply", replyFailTransport));
            assertTrue(replyDone.await(2, TimeUnit.SECONDS));

            // 2. Failed post-ACK edit (5xx / ambiguous)
            FakeTransport editFailTransport = new FakeTransport();
            editFailTransport.nextEditResult = InteractionTransport.TransportResult.ambiguousFailure("502", null);
            subsystem.getDispatcher().dispatchSlash(createSlashRequest(2002L, "failedit", editFailTransport));
            assertTrue(editDone.await(2, TimeUnit.SECONDS));
            assertTrue(observedEditError.get() instanceof InteractionDeliveryException
                    || (observedEditError.get() != null
                    && observedEditError.get().getCause() instanceof InteractionDeliveryException));

            // 3. Failed autocomplete delivery (10062)
            FakeTransport acFailTransport = new FakeTransport();
            acFailTransport.nextAutocompleteResult = InteractionTransport.TransportResult.unknownInteraction("expired", null);
            subsystem.getDispatcher().dispatchAutocomplete(createAutocompleteRequest(2003L, "failedit", "q", acFailTransport));
            assertTrue(acDone.await(2, TimeUnit.SECONDS));
            assertTrue(observedAcError.get() instanceof InteractionDeliveryException);

            // Give stage.whenComplete a moment on executor if needed by awaiting drain
            subsystem.getDispatcher().getOrCreateGate("delivery-ext").awaitDrain(TimeUnit.SECONDS.toNanos(2));

            assertEquals(3L, subsystem.getMetrics().getDeliveryFailures());
            assertEquals(3L, subsystem.getMetrics().getPerExtensionDeliveryFailures("delivery-ext"));
            assertEquals(0L, subsystem.getMetrics().getHandlerFailures());
            assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY,
                    subsystem.getHealthMonitor().getHealthState("delivery-ext"));
        } finally {
            subsystem.shutdown(() -> {});
        }
    }

    @Test
    void discordServiceOnGatewayReadyTriggersCommandSubsystemSyncForConnectedGuilds() throws Exception {
        Map<ScopeKey, List<SlashCommandDefinition>> syncedByScope = new ConcurrentHashMap<>();
        CountDownLatch globalSynced = new CountDownLatch(1);
        CountDownLatch guildSynced = new CountDownLatch(1);
        CommandSubsystem subsystem = new CommandSubsystem(
                "1.5.0",
                () -> IntegrationMode.BOT,
                tempDir.resolve("extensions-jda"),
                Logger.getLogger("MineBridgeJdaWiringTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> {
                    syncedByScope.put(scope, List.copyOf(cmds));
                    if (scope.equals(ScopeKey.global())) {
                        globalSynced.countDown();
                    } else if (scope.equals(ScopeKey.guild(888L))) {
                        guildSynced.countDown();
                    }
                    return CompletableFuture.completedFuture(SyncOutcome.success());
                },
                0L,
                System::nanoTime);

        ExtensionDescriptor desc = ExtensionDescriptor.builder()
                .id("jda-ext")
                .name("JDA Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();
        subsystem.getBootstrap().register(desc, new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                context.getSlashCommands().register(SlashCommandDefinition.builder()
                        .name("hello")
                        .description("Hello")
                        .scope(CommandScope.guild(888L))
                        .handler(ctx -> CompletableFuture.completedFuture(null))
                        .build());
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        }, MineBridgeCapability.SLASH_COMMANDS);
        subsystem.enableExtensions();

        Guild guildProxy = (Guild) Proxy.newProxyInstance(
                Guild.class.getClassLoader(), new Class<?>[]{Guild.class},
                (p, m, a) -> "getIdLong".equals(m.getName()) ? 888L : null);
        JDA jdaProxy = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(), new Class<?>[]{JDA.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getGuilds" -> List.of(guildProxy);
                    case "getStatus" -> JDA.Status.CONNECTED;
                    default -> null;
                });

        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = getClass().getResourceAsStream("/config.yml")) {
            if (stream != null) {
                YamlConfiguration defaults = new YamlConfiguration();
                defaults.load(new java.io.InputStreamReader(stream, java.nio.charset.StandardCharsets.UTF_8));
                yaml.setDefaults(defaults);
            }
        }
        yaml.load(new StringReader(
                "discord:\n"
                        + "  mode: BOT\n"
                        + "  bot-token: \"synthetic-test-bot-token-12345\"\n"
                        + "  channel-id: \"123456789012345678\"\n"
                        + "server:\n"
                        + "  name: \"TestServer\"\n"
                        + "startup:\n"
                        + "  banner: false\n"));
        ConfigManager cfg = new ConfigManager((org.bukkit.plugin.Plugin) null);
        cfg.commit(cfg.candidateFrom(yaml, null));

        DiscordService discordService = new DiscordService(
                null, cfg, settings -> jdaProxy, msg -> {}, msg -> {});
        discordService.setCommandSubsystem(subsystem);
        try {
            assertTrue(discordService.start(null));
            discordService.onGatewayReady(jdaProxy);
            assertTrue(globalSynced.await(2, TimeUnit.SECONDS));
            assertTrue(guildSynced.await(2, TimeUnit.SECONDS));
            assertTrue(syncedByScope.get(ScopeKey.guild(888L)).stream()
                    .anyMatch(c -> c.getName().equals("hello")));
        } finally {
            subsystem.shutdown(discordService::stop);
        }
    }

    private static CommandAutoCompleteInteractionEvent createInvalidIntAutocompleteEvent(
            long id, String cmdName, String optionName, String rawValue, AtomicBoolean emptyQueued) {
        User user = (User) Proxy.newProxyInstance(
                User.class.getClassLoader(), new Class<?>[]{User.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 1L;
                    case "getName" -> "steve";
                    case "getGlobalName" -> null;
                    case "isBot" -> false;
                    default -> null;
                });
        AutoCompleteQuery query;
        try {
            net.dv8tion.jda.api.interactions.commands.OptionMapping mapping =
                    (net.dv8tion.jda.api.interactions.commands.OptionMapping)
                            net.dv8tion.jda.api.interactions.commands.OptionMapping.class.getConstructors()[0]
                                    .newInstance(
                                            net.dv8tion.jda.api.utils.data.DataObject.empty()
                                                    .put("name", optionName)
                                                    .put("type", OptionType.INTEGER.getKey())
                                                    .put("value", rawValue),
                                            null, null, null);
            query = new AutoCompleteQuery(mapping);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        AutoCompleteCallbackAction action = (AutoCompleteCallbackAction) Proxy.newProxyInstance(
                AutoCompleteCallbackAction.class.getClassLoader(),
                new Class<?>[]{AutoCompleteCallbackAction.class},
                (p, m, a) -> {
                    if ("queue".equals(m.getName())) {
                        emptyQueued.set(true);
                    }
                    return null;
                });
        net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction interaction =
                (net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction) Proxy.newProxyInstance(
                        net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction.class.getClassLoader(),
                        new Class<?>[]{net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction.class},
                        (p, m, a) -> switch (m.getName()) {
                            case "getIdLong" -> id;
                            case "getName" -> cmdName;
                            case "getFocusedOption" -> query;
                            case "getUser" -> user;
                            case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.ENGLISH_US;
                            case "getContext" -> InteractionContextType.GUILD;
                            case "getTimeCreated" -> OffsetDateTime.now();
                            case "isGuildCommand", "isFromGuild" -> false;
                            case "getOptions" -> List.of();
                            case "replyChoices" -> {
                                @SuppressWarnings("unchecked")
                                java.util.Collection<?> choices = (java.util.Collection<?>) a[0];
                                assertTrue(choices.isEmpty());
                                yield action;
                            }
                            default -> null;
                        });
        JDA jda = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(), new Class<?>[]{JDA.class}, (p, m, a) -> null);
        return new CommandAutoCompleteInteractionEvent(jda, 1L, interaction);
    }

    private static InteractionDispatcher.SlashRequest createSlashRequest(
            long id, String name, FakeTransport transport) {
        long now = System.nanoTime();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, now, System::nanoTime);
        DiscordUser user = new DiscordUser(1L, "steve", Optional.empty(), false);
        SlashCommandContext ctx = new SlashCommandContext() {
            @Override public long getInteractionId() { return id; }
            @Override public String getCommandName() { return name; }
            @Override public Optional<String> getSubcommandGroup() { return Optional.empty(); }
            @Override public Optional<String> getSubcommandName() { return Optional.empty(); }
            @Override public CommandScope getScope() { return CommandScope.global(); }
            @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
            @Override public InteractionActor getActor() { return new InteractionActor(user, Optional.empty()); }
            @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordChannel> getChannel() { return Optional.empty(); }
            @Override public String getInteractionLocaleTag() { return "en-US"; }
            @Override public Optional<com.minebridge.api.command.DiscordLocale> getInteractionLocale() {
                return Optional.of(com.minebridge.api.command.DiscordLocale.ENGLISH_US);
            }
            @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordLocale> getGuildLocale() { return Optional.empty(); }
            @Override public Instant getCreatedAt() { return Instant.EPOCH; }
            @Override public InteractionResponder getResponder() { return responder; }
            @Override public Map<String, com.minebridge.api.command.CommandOptionValue> getOptions() { return Map.of(); }
        };
        return new InteractionDispatcher.SlashRequest() {
            @Override public long interactionId() { return id; }
            @Override public ScopeKey scopeKey() { return ScopeKey.global(); }
            @Override public String commandName() { return name; }
            @Override public String subcommandGroup() { return null; }
            @Override public String subcommandName() { return null; }
            @Override public long receivedNanos() { return now; }
            @Override public SlashCommandContext context() { return ctx; }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() {
                return new InteractionDispatcher.EmergencyResponder() {
                    @Override public void sendUnavailable() {}
                    @Override public void sendBusy() {}
                    @Override public void sendEmptyAutocomplete() {}
                };
            }
        };
    }

    private static InteractionDispatcher.AutocompleteRequest createAutocompleteRequest(
            long id, String name, String optionName, FakeTransport transport) {
        long now = System.nanoTime();
        long deadline = now + (InteractionDispatcher.SLASH_ACK_DEADLINE_NANOS
                - InteractionDispatcher.AUTOCOMPLETE_SAFETY_MARGIN_NANOS);
        CoreAutocompleteResponder responder = new CoreAutocompleteResponder(
                transport, CommandOptionType.INTEGER, deadline, System::nanoTime);
        DiscordUser user = new DiscordUser(1L, "steve", Optional.empty(), false);
        com.minebridge.api.command.AutocompleteContext ctx = new com.minebridge.api.command.AutocompleteContext() {
            @Override public long getInteractionId() { return id; }
            @Override public String getCommandName() { return name; }
            @Override public Optional<String> getSubcommandGroup() { return Optional.empty(); }
            @Override public Optional<String> getSubcommandName() { return Optional.empty(); }
            @Override public CommandScope getScope() { return CommandScope.global(); }
            @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
            @Override public InteractionActor getActor() { return new InteractionActor(user, Optional.empty()); }
            @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordChannel> getChannel() { return Optional.empty(); }
            @Override public String getInteractionLocaleTag() { return "en-US"; }
            @Override public Optional<com.minebridge.api.command.DiscordLocale> getInteractionLocale() {
                return Optional.of(com.minebridge.api.command.DiscordLocale.ENGLISH_US);
            }
            @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
            @Override public Optional<com.minebridge.api.command.DiscordLocale> getGuildLocale() { return Optional.empty(); }
            @Override public Instant getCreatedAt() { return Instant.EPOCH; }
            @Override public com.minebridge.api.command.AutocompleteResponder getResponder() { return responder; }
            @Override public FocusedOptionValue getFocusedOption() {
                return new FocusedOptionValue.IntegerFocusedValue(optionName, 10L);
            }
            @Override public Map<String, com.minebridge.api.command.CommandOptionValue> getEnteredOptions() { return Map.of(); }
        };
        return new InteractionDispatcher.AutocompleteRequest() {
            @Override public long interactionId() { return id; }
            @Override public ScopeKey scopeKey() { return ScopeKey.global(); }
            @Override public String commandName() { return name; }
            @Override public String subcommandGroup() { return null; }
            @Override public String subcommandName() { return null; }
            @Override public String focusedOptionName() { return optionName; }
            @Override public long receivedNanos() { return now; }
            @Override public com.minebridge.api.command.AutocompleteContext context() { return ctx; }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() {
                return new InteractionDispatcher.EmergencyResponder() {
                    @Override public void sendUnavailable() {}
                    @Override public void sendBusy() {}
                    @Override public void sendEmptyAutocomplete() {}
                };
            }
        };
    }

    private static final class FakeTransport implements InteractionTransport {
        volatile String lastReplyText;
        volatile Runnable onInitialReply = () -> {};
        volatile Runnable onAutocomplete = () -> {};
        volatile TransportResult nextInitialResult = TransportResult.success();
        volatile TransportResult nextEditResult = TransportResult.success();
        volatile TransportResult nextAutocompleteResult = TransportResult.success();

        @Override
        public CompletableFuture<TransportResult> sendInitialReply(
                CommandReply reply, com.minebridge.api.command.ResponseVisibility visibility) {
            lastReplyText = reply.getContent();
            onInitialReply.run();
            return CompletableFuture.completedFuture(nextInitialResult);
        }

        @Override
        public CompletableFuture<TransportResult> sendDeferReply(com.minebridge.api.command.ResponseVisibility visibility) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }

        @Override
        public CompletableFuture<TransportResult> sendEditOriginal(CommandReply reply) {
            return CompletableFuture.completedFuture(nextEditResult);
        }

        @Override
        public CompletableFuture<TransportResult> sendDeleteOriginal() {
            return CompletableFuture.completedFuture(TransportResult.success());
        }

        @Override
        public CompletableFuture<TransportResult> sendFollowup(
                CommandReply reply, com.minebridge.api.command.ResponseVisibility visibility) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }

        @Override
        public CompletableFuture<TransportResult> sendAutocompleteChoices(List<CommandChoice> choices) {
            onAutocomplete.run();
            return CompletableFuture.completedFuture(nextAutocompleteResult);
        }
    }
}
