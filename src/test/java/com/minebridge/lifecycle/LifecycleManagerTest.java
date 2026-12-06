package com.minebridge.lifecycle;

import com.minebridge.command.MineBridgeStatus;
import com.minebridge.config.ConfigManager;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.IntegrationMode;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.LuckPermsHook;
import okhttp3.*;
import okio.Timeout;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
<<<<<<< HEAD
=======
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
>>>>>>> origin/main
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LifecycleManagerTest {

    private static final String BOT_TOKEN = "synthetic-test-bot-token-12345";
    private static final String CHANNEL_ID = "123456789012345678";
    private static final String WEBHOOK_SECRET = "invalid-test-token-placeholder";
    private static final String WEBHOOK_URL =
            "https://invalid.discord.test/api/webhooks/invalid-placeholder/" + WEBHOOK_SECRET;

    private static Call.Factory noopCallFactory() {
        return request -> new Call() {
            @Override public Request request() { return request; }
            @Override public Response execute() {
                return new Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body(ResponseBody.create("", MediaType.get("application/json")))
                        .build();
            }
            @Override public void enqueue(Callback responseCallback) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };
    }

    private ConfigManager.Settings createWebhookSettings(String webhookUrl) {
        ConfigManager.Candidate botCandidate = createCandidate(botConfigYaml());
        ConfigManager.Settings base = botCandidate.settings();
        return new ConfigManager.Settings(
                IntegrationMode.WEBHOOK,
                base.botToken(),
                base.channelId(),
                base.chatEnabled(),
                base.eventsEnabled(),
                base.messages(),
                base.serverStatusEnabled(),
                base.playerListEnabled(),
                base.deathMessages(),
                base.achievements(),
                base.discordEvents(),
                new ConfigManager.WebhookSettings(webhookUrl, "{player}", ""),
                base.serverName(),
                base.embedFooter(),
                base.updateCheckerEnabled());
    }

    private ConfigManager.Candidate validWebhookCandidate() {
        return new ConfigManager.Candidate(
                createWebhookSettings("https://discord.com/api/webhooks/123456789012345678/mock-token"),
                List.of());
    }

    private ConfigManager.Candidate createCandidate(String yaml) {
        YamlConfiguration config = new YamlConfiguration();
        try {
            try (var stream = getClass().getResourceAsStream("/config.yml")) {
                if (stream != null) {
                    YamlConfiguration defaults = new YamlConfiguration();
                    defaults.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
                    config.setDefaults(defaults);
                }
            }
            config.load(new StringReader(yaml));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        ConfigManager manager = new ConfigManager(null);
        return manager.candidateFrom(config, null);
    }

    private ConfigManager createConfig(String yaml) {
        if (yaml.contains("WEBHOOK")) {
            ConfigManager manager = new ConfigManager(null);
            manager.commit(new ConfigManager.Candidate(createWebhookSettings(WEBHOOK_URL), List.of()));
            return manager;
        }
        ConfigManager.Candidate candidate = createCandidate(yaml);
        ConfigManager manager = new ConfigManager(null);
        manager.commit(candidate);
        return manager;
    }

    private String botConfigYaml() {
        return """
                discord:
                  mode: BOT
                  bot-token: "%s"
                  channel-id: "%s"
                server:
                  name: "TestServer"
                """.formatted(BOT_TOKEN, CHANNEL_ID);
    }

    private String webhookConfigYaml() {
        return """
                discord:
                  mode: WEBHOOK
                  webhook:
                    url: "%s"
                    username: "{player}"
                server:
                  name: "TestServer"
                """.formatted(WEBHOOK_URL);
    }

    @Test
    void botOnlyInitialization() {
        ConfigManager config = createConfig(botConfigYaml());
        AtomicInteger discordCreated = new AtomicInteger();
        AtomicInteger webhookCreated = new AtomicInteger();
        AtomicBoolean schedulerStarted = new AtomicBoolean();

        LifecycleManager manager = new LifecycleManager(
                config,
                new LuckPermsHook(() -> true, uuid -> "[Admin] "),
                cfg -> {
                    discordCreated.incrementAndGet();
                    return new DiscordService(null, cfg, null, msg -> {}, msg -> {});
                },
                cfg -> {
                    webhookCreated.incrementAndGet();
                    return new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {});
                },
                Runnable::run,
                () -> schedulerStarted.set(true),
                () -> schedulerStarted.set(false),
                msg -> {},
                msg -> {},
                () -> 5000L);

        manager.start();

        assertEquals(1, discordCreated.get());
        assertEquals(0, webhookCreated.get());
        assertTrue(schedulerStarted.get());
        assertNotNull(manager.getDiscordService());
        assertNull(manager.getWebhookService());
        assertEquals(IntegrationMode.BOT, manager.getStatus().mode());
    }

    @Test
    void webhookOnlyInitializationAndNoJdaGateway() {
        ConfigManager config = createConfig(webhookConfigYaml());
        AtomicInteger discordCreated = new AtomicInteger();
        AtomicInteger webhookCreated = new AtomicInteger();
        AtomicBoolean schedulerStarted = new AtomicBoolean();

        LifecycleManager manager = new LifecycleManager(
                config,
                () -> validWebhookCandidate(),
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> {
                    discordCreated.incrementAndGet();
                    return new DiscordService(null, cfg, null, msg -> {}, msg -> {});
                },
                cfg -> {
                    webhookCreated.incrementAndGet();
                    return new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {});
                },
                Runnable::run,
                () -> schedulerStarted.set(true),
                () -> schedulerStarted.set(false),
                msg -> {},
                msg -> {},
                () -> 5000L);

        manager.start();

        assertEquals(0, discordCreated.get());
        assertEquals(1, webhookCreated.get());
        assertFalse(schedulerStarted.get());
        assertNull(manager.getDiscordService());
        assertNotNull(manager.getWebhookService());
        assertEquals(IntegrationMode.WEBHOOK, manager.getStatus().mode());
        assertEquals("READY", manager.getStatus().discordState());
        assertTrue(manager.getStatus().channelAvailable());
    }

    @Test
    void botToWebhookReloadTransitionsCleanly() {
        ConfigManager config = createConfig(botConfigYaml());
        AtomicInteger discordCreated = new AtomicInteger();
        AtomicInteger webhookCreated = new AtomicInteger();
        AtomicBoolean schedulerStarted = new AtomicBoolean();

        LifecycleManager manager = new LifecycleManager(
                config,
                new LuckPermsHook(() -> true, uuid -> "[Mod] "),
                cfg -> {
                    discordCreated.incrementAndGet();
                    return new DiscordService(null, cfg, null, msg -> {}, msg -> {});
                },
                cfg -> {
                    webhookCreated.incrementAndGet();
                    return new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {});
                },
                Runnable::run,
                () -> schedulerStarted.set(true),
                () -> schedulerStarted.set(false),
                msg -> {},
                msg -> {},
                () -> 5000L);

        manager.start();
        assertTrue(schedulerStarted.get());
        assertNotNull(manager.getDiscordService());
        assertNull(manager.getWebhookService());

        // Switch config candidate to WEBHOOK mode
        ConfigManager.Candidate webhookCandidate =
                validWebhookCandidate();
        ConfigManager.Candidate initialBotCandidate = createCandidate(botConfigYaml());

        AtomicReference<ConfigManager.Candidate> candidateRef =
                new AtomicReference<>(initialBotCandidate);

        LifecycleManager managerWithCandidate = new LifecycleManager(
                config,
                candidateRef::get,
                new LuckPermsHook(() -> true, uuid -> "[Mod] "),
                cfg -> {
                    discordCreated.incrementAndGet();
                    return new DiscordService(null, cfg, null, msg -> {}, msg -> {});
                },
                cfg -> {
                    webhookCreated.incrementAndGet();
                    return new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {});
                },
                Runnable::run,
                () -> schedulerStarted.set(true),
                () -> schedulerStarted.set(false),
                msg -> {},
                msg -> {},
                () -> 5000L);

        managerWithCandidate.start();
        assertTrue(schedulerStarted.get());

        // Update candidate for reload
        candidateRef.set(webhookCandidate);
        AtomicReference<ReloadResult> resultRef = new AtomicReference<>();
        managerWithCandidate.reload(resultRef::set);

        assertNotNull(resultRef.get());
        assertTrue(resultRef.get().successful());
        assertFalse(schedulerStarted.get(), "Scheduler must be canceled upon switching to WEBHOOK");
        assertNull(managerWithCandidate.getDiscordService(), "DiscordService must be null in WEBHOOK mode");
        assertNotNull(managerWithCandidate.getWebhookService(), "WebhookService must be active");
        assertEquals(IntegrationMode.WEBHOOK, managerWithCandidate.getStatus().mode());
    }

    @Test
    void webhookToBotReloadTransitionsCleanly() {
        ConfigManager configWithWebhook = createConfig(webhookConfigYaml());
        ConfigManager.Candidate initialWebhookCandidate =
                validWebhookCandidate();
        ConfigManager.Candidate botCandidate = createCandidate(botConfigYaml());

        AtomicReference<ConfigManager.Candidate> candidateRef =
                new AtomicReference<>(initialWebhookCandidate);
        AtomicBoolean schedulerActive = new AtomicBoolean(false);

        net.dv8tion.jda.api.JDA mockJda = (net.dv8tion.jda.api.JDA) java.lang.reflect.Proxy.newProxyInstance(
                net.dv8tion.jda.api.JDA.class.getClassLoader(),
                new Class<?>[]{net.dv8tion.jda.api.JDA.class},
                (proxy, method, args) -> {
                    if ("getStatus".equals(method.getName())) {
                        return net.dv8tion.jda.api.JDA.Status.CONNECTED;
                    }
                    return null;
                });

        LifecycleManager manager = new LifecycleManager(
                configWithWebhook,
                candidateRef::get,
                new LuckPermsHook(() -> true, uuid -> ""),
                cfg -> new DiscordService(null, cfg, settings -> mockJda, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> schedulerActive.set(true),
                () -> schedulerActive.set(false),
                msg -> {},
                msg -> {},
                () -> 1000L);

        manager.start();
        assertEquals(IntegrationMode.WEBHOOK, manager.getStatus().mode());
        assertFalse(schedulerActive.get());

        // Perform reload to switch to BOT
        candidateRef.set(botCandidate);
        AtomicReference<ReloadResult> reloadResult = new AtomicReference<>();
        manager.reload(reloadResult::set);

        assertNotNull(reloadResult.get());
        assertTrue(reloadResult.get().successful());
        assertTrue(schedulerActive.get(), "Scheduler must be started for BOT mode");
        assertNotNull(manager.getDiscordService(), "DiscordService must be active");
        assertNull(manager.getWebhookService(), "WebhookService must be null in BOT mode");
        assertEquals(IntegrationMode.BOT, manager.getStatus().mode());
    }

    @Test
    void invalidConfigurationDuringReloadPreservesActiveState() {
        ConfigManager config = createConfig(webhookConfigYaml());
        ConfigManager.Candidate initialWebhookCandidate =
                validWebhookCandidate();
        ConfigManager.Candidate invalidCandidate = new ConfigManager.Candidate(
                config.currentSettings(), List.of("Invalid webhook URL host"));

        AtomicReference<ConfigManager.Candidate> candidateRef =
                new AtomicReference<>(initialWebhookCandidate);

        LifecycleManager manager = new LifecycleManager(
                config,
                candidateRef::get,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 1000L);

        manager.start();
        assertNotNull(manager.getWebhookService());

        // Set invalid candidate for reload
        candidateRef.set(invalidCandidate);
        AtomicReference<ReloadResult> reloadResult = new AtomicReference<>();
        manager.reload(reloadResult::set);

        assertNotNull(reloadResult.get());
        assertFalse(reloadResult.get().successful());
        assertTrue(reloadResult.get().message().contains("Invalid webhook URL host"));
        // Service remains active and not broken
        assertNotNull(manager.getWebhookService());
    }

    @Test
    void initializationFailureAndCleanup() {
        // 1. Initial BOT failure
        ConfigManager.Candidate invalidBot = new ConfigManager.Candidate(
                createConfig(botConfigYaml()).currentSettings(), List.of("Invalid bot token"));
        ConfigManager botConfig = createConfig(botConfigYaml());
        AtomicBoolean botScheduler = new AtomicBoolean(false);

        LifecycleManager botManager = new LifecycleManager(
                botConfig,
                () -> invalidBot,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> botScheduler.set(true),
                () -> botScheduler.set(false),
                msg -> {},
                msg -> {},
                () -> 0L);

        botManager.start();
        assertFalse(botScheduler.get(), "Scheduler must not start on invalid BOT config");
        assertEquals("INVALID_CONFIGURATION", botManager.getStatus().discordState());
        botManager.shutdown();
        assertTrue(botManager.isStopping());

        // 2. Initial WEBHOOK failure
        ConfigManager webhookConfig = createConfig(webhookConfigYaml());
        ConfigManager.Candidate invalidWebhook = new ConfigManager.Candidate(
                webhookConfig.currentSettings(), List.of("Invalid webhook URL host"));

        LifecycleManager webhookManager = new LifecycleManager(
                webhookConfig,
                () -> invalidWebhook,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 0L);

        webhookManager.start();
        assertEquals("INVALID_WEBHOOK", webhookManager.getStatus().discordState());
        assertFalse(webhookManager.getStatus().channelAvailable());
        webhookManager.shutdown();
        assertTrue(webhookManager.isStopping());
    }

    @Test
    void repeatedReloadReusesListenersWithoutDuplication() {
        ConfigManager config = createConfig(webhookConfigYaml());
        ConfigManager.Candidate validWebhookCandidate =
                validWebhookCandidate();
        LifecycleManager manager = new LifecycleManager(
                config,
                () -> validWebhookCandidate,
                new LuckPermsHook(() -> true, uuid -> "[Tester] "),
                cfg -> new DiscordService(null, cfg, null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 2000L);

        manager.start();
        var initialNotifier = manager.getEventNotifier();
        var initialChatListener = manager.getChatListener();

        // Reload 3 times
        for (int i = 0; i < 3; i++) {
            AtomicReference<ReloadResult> res = new AtomicReference<>();
            manager.reload(res::set);
            assertTrue(res.get().successful());
            // Listener and Notifier instances must remain identical (no duplicate listener registrations)
            assertSame(initialNotifier, manager.getEventNotifier());
            assertSame(initialChatListener, manager.getChatListener());
        }
    }

    @Test
    void idempotentShutdown() {
        ConfigManager config = createConfig(webhookConfigYaml());
        AtomicInteger cancels = new AtomicInteger();

        LifecycleManager manager = new LifecycleManager(
                config,
                () -> validWebhookCandidate(),
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                cancels::incrementAndGet,
                msg -> {},
                msg -> {},
                () -> 1000L);

        manager.start();
        assertFalse(manager.isStopping());

        // Call shutdown twice
        manager.shutdown();
        assertTrue(manager.isStopping());
        assertEquals(1, cancels.get());

        manager.shutdown();
        assertTrue(manager.isStopping());
        assertEquals(1, cancels.get(), "Shutdown must be idempotent");

        // Reload after shutdown should fail gracefully
        AtomicReference<ReloadResult> res = new AtomicReference<>();
        manager.reload(res::set);
        assertNotNull(res.get());
        assertFalse(res.get().successful());
        assertTrue(res.get().message().contains("shutting down"));
    }

    @Test
    void statusOutputForBothModesAndNoSecretsExposed() {
        List<String> logMessages = new ArrayList<>();

        // 1. Webhook mode status
        ConfigManager webhookConfig = createConfig(webhookConfigYaml());
        LifecycleManager webhookManager = new LifecycleManager(
                webhookConfig,
                () -> validWebhookCandidate(),
                new LuckPermsHook(() -> true, uuid -> "[Admin] "),
                cfg -> new DiscordService(null, cfg, null, logMessages::add, logMessages::add),
                cfg -> new WebhookService(cfg, noopCallFactory(), logMessages::add, logMessages::add),
                Runnable::run,
                () -> {},
                () -> {},
                logMessages::add,
                logMessages::add,
                () -> 3600_000L);

        webhookManager.start();
        MineBridgeStatus webhookStatus = webhookManager.getStatus();
        List<String> webhookLines = webhookStatus.formatLines();

        assertTrue(webhookLines.stream().anyMatch(l -> l.contains("Mode: §fWEBHOOK")));
        assertTrue(webhookLines.stream().anyMatch(l -> l.contains("Webhook status: §aREADY")));
        assertTrue(webhookLines.stream().anyMatch(l -> l.contains("Webhook destination: §aValid")));
        assertTrue(webhookLines.stream().anyMatch(l -> l.contains("LuckPerms: §aAvailable")));
        assertTrue(webhookLines.stream().anyMatch(l -> l.contains("Plugin uptime: §f1h 0m")));

        // 2. Bot mode status
        ConfigManager botConfig = createConfig(botConfigYaml());
        LifecycleManager botManager = new LifecycleManager(
                botConfig,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, null, logMessages::add, logMessages::add),
                cfg -> new WebhookService(cfg, noopCallFactory(), logMessages::add, logMessages::add),
                Runnable::run,
                () -> {},
                () -> {},
                logMessages::add,
                logMessages::add,
                () -> 120_000L);

        botManager.start();
        MineBridgeStatus botStatus = botManager.getStatus();
        List<String> botLines = botStatus.formatLines();

        assertTrue(botLines.stream().anyMatch(l -> l.contains("Mode: §fBOT")));
        assertTrue(botLines.stream().anyMatch(l -> l.contains("Discord: ")));
        assertTrue(botLines.stream().anyMatch(l -> l.contains("LuckPerms: §cUnavailable")));

        // 3. Strict verification: NO secrets appear in any status lines or log messages
        for (String line : webhookLines) {
            assertFalse(line.contains(WEBHOOK_SECRET), "Webhook secret found in status line: " + line);
            assertFalse(line.contains(BOT_TOKEN), "Bot token found in status line: " + line);
        }
        for (String line : botLines) {
            assertFalse(line.contains(WEBHOOK_SECRET), "Webhook secret found in status line: " + line);
            assertFalse(line.contains(BOT_TOKEN), "Bot token found in status line: " + line);
        }
        for (String log : logMessages) {
            assertFalse(log.contains(WEBHOOK_SECRET), "Webhook secret found in log message: " + log);
            assertFalse(log.contains(BOT_TOKEN), "Bot token found in log message: " + log);
        }
    }
<<<<<<< HEAD
=======

    private static ConfigManager.Settings createServerEventsSettings(
            IntegrationMode mode,
            IntegrationMode hybridDelivery,
            String webhookUrl,
            boolean startEnabled,
            boolean stopEnabled) {
        ConfigManager.DiscordEventsSettings discordEvents = new ConfigManager.DiscordEventsSettings(
                true, true, "",
                true, "", true, true, true,
                false, "", Map.of(), false,
                false, "", false, false, false,
                true, CHANNEL_ID, startEnabled, stopEnabled);
        return new ConfigManager.Settings(
                mode,
                BOT_TOKEN,
                CHANNEL_ID,
                true,
                true,
                Map.of(),
                true,
                true,
                new ConfigManager.DeathSettings(false, false, false, false, false, "", "", "", 0, Map.of(), Map.of()),
                new ConfigManager.AchievementSettings(false, false, false, false, "", "", "", "", "", "", "", 0, Map.of()),
                discordEvents,
                new ConfigManager.WebhookSettings(webhookUrl, "{player}", ""),
                "TestServer",
                new ConfigManager.EmbedFooterSettings("", ""),
                true,
                ConfigManager.defaultCrossWorldSettings(),
                new ConfigManager.HybridSettings(hybridDelivery),
                ConfigManager.defaultChatFormattingSettings());
    }

    private static net.dv8tion.jda.api.JDA createServerEventMockJda(
            net.dv8tion.jda.api.JDA.Status status,
            List<net.dv8tion.jda.api.utils.messages.MessageCreateData> capturedMessages,
            ExecutorService asyncQueueExecutor,
            AtomicBoolean jdaShutdown,
            List<Boolean> shutdownStateAtDelivery) {
        return (net.dv8tion.jda.api.JDA) java.lang.reflect.Proxy.newProxyInstance(
                net.dv8tion.jda.api.JDA.class.getClassLoader(),
                new Class<?>[]{net.dv8tion.jda.api.JDA.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getStatus".equals(name)) {
                        return status;
                    }
                    if ("shutdownNow".equals(name) || "shutdown".equals(name)) {
                        if (jdaShutdown != null) {
                            jdaShutdown.set(true);
                        }
                        return null;
                    }
                    if ("getTextChannelById".equals(name)) {
                        return java.lang.reflect.Proxy.newProxyInstance(
                                net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class.getClassLoader(),
                                new Class<?>[]{net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class},
                                (cProxy, cMethod, cArgs) -> {
                                    if ("sendMessage".equals(cMethod.getName())
                                            && cArgs != null && cArgs.length > 0
                                            && cArgs[0] instanceof net.dv8tion.jda.api.utils.messages.MessageCreateData data) {
                                        return java.lang.reflect.Proxy.newProxyInstance(
                                                net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class.getClassLoader(),
                                                new Class<?>[]{net.dv8tion.jda.api.requests.restaction.MessageCreateAction.class},
                                                (mProxy, mMethod, mArgs) -> {
                                                    if ("queue".equals(mMethod.getName())
                                                            && mArgs != null && mArgs.length >= 1
                                                            && mArgs[0] instanceof java.util.function.Consumer<?> rawConsumer) {
                                                        @SuppressWarnings("unchecked")
                                                        java.util.function.Consumer<Object> success =
                                                                (java.util.function.Consumer<Object>) rawConsumer;
                                                        Runnable deliver = () -> {
                                                            if (shutdownStateAtDelivery != null && jdaShutdown != null) {
                                                                shutdownStateAtDelivery.add(jdaShutdown.get());
                                                            }
                                                            capturedMessages.add(data);
                                                            success.accept(null);
                                                        };
                                                        if (asyncQueueExecutor != null) {
                                                            asyncQueueExecutor.execute(deliver);
                                                        } else {
                                                            deliver.run();
                                                        }
                                                        return null;
                                                    }
                                                    return mProxy;
                                                });
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
    }

    @Test
    void botAndHybridBotStartupWithSynchronousExecutorSendServerStartNotification() {
        for (IntegrationMode mode : List.of(IntegrationMode.BOT, IntegrationMode.HYBRID)) {
            ConfigManager config = new ConfigManager(null);
            ConfigManager.Settings settings = createServerEventsSettings(
                    mode, IntegrationMode.BOT,
                    "https://discord.com/api/webhooks/123456789012345678/mock-token",
                    true, false);
            ConfigManager.Candidate candidate = new ConfigManager.Candidate(settings, List.of());
            config.commit(candidate);

            List<net.dv8tion.jda.api.utils.messages.MessageCreateData> sent = new ArrayList<>();
            net.dv8tion.jda.api.JDA mockJda = createServerEventMockJda(
                    net.dv8tion.jda.api.JDA.Status.CONNECTED, sent, null, null, null);

            LifecycleManager manager = new LifecycleManager(
                    config,
                    () -> candidate,
                    new LuckPermsHook(() -> false, uuid -> ""),
                    cfg -> new DiscordService(null, cfg, ignored -> mockJda, msg -> {}, msg -> {}),
                    cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                    Runnable::run,
                    () -> {},
                    () -> {},
                    msg -> {},
                    msg -> {},
                    () -> 100L);

            manager.start();

            assertEquals(1, sent.size(), "Server online notification must not be dropped in " + mode + " mode");
            assertEquals("Server is online", sent.get(0).getEmbeds().get(0).getDescription());
            manager.shutdown();
        }
    }

    @Test
    void shutdownDeliversServerStopInWebhookAndBotModesWithoutDuplicates() {
        // 1. WEBHOOK shutdown drains serverStopped embed over HTTP
        List<String> executedWebhookBodies = new ArrayList<>();
        Call.Factory captureFactory = request -> new Call() {
            @Override public Request request() { return request; }
            @Override public Response execute() throws java.io.IOException {
                okio.Buffer buffer = new okio.Buffer();
                if (request.body() != null) {
                    request.body().writeTo(buffer);
                }
                executedWebhookBodies.add(buffer.readUtf8());
                return new Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body(ResponseBody.create("", MediaType.get("application/json")))
                        .build();
            }
            @Override public void enqueue(Callback responseCallback) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };

        ConfigManager webhookConfig = new ConfigManager(null);
        ConfigManager.Candidate webhookCandidate = new ConfigManager.Candidate(
                createServerEventsSettings(
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.WEBHOOK,
                        "https://discord.com/api/webhooks/123456789012345678/mock-token",
                        true, true),
                List.of());
        webhookConfig.commit(webhookCandidate);
        LifecycleManager webhookManager = new LifecycleManager(
                webhookConfig,
                () -> webhookCandidate,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, null, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, captureFactory, msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);
        webhookManager.start();
        webhookManager.shutdown();
        webhookManager.shutdown();

        assertEquals(2, executedWebhookBodies.size(),
                "Expected 1 Server online + 1 Server offline HTTP payload");
        assertTrue(executedWebhookBodies.get(1).contains("Server is offline"));

        // 2. BOT shutdown completes async serverStopped embed BEFORE jda.shutdownNow()
        ExecutorService botExecutor = Executors.newSingleThreadExecutor();
        try {
            ConfigManager botConfig = new ConfigManager(null);
            ConfigManager.Candidate botCandidate = new ConfigManager.Candidate(
                    createServerEventsSettings(IntegrationMode.BOT, IntegrationMode.BOT, "", false, true),
                    List.of());
            botConfig.commit(botCandidate);

            List<net.dv8tion.jda.api.utils.messages.MessageCreateData> botMessages = new ArrayList<>();
            AtomicBoolean jdaShutdown = new AtomicBoolean(false);
            List<Boolean> shutdownDuringSend = new ArrayList<>();
            net.dv8tion.jda.api.JDA mockJda = createServerEventMockJda(
                    net.dv8tion.jda.api.JDA.Status.CONNECTED,
                    botMessages,
                    botExecutor,
                    jdaShutdown,
                    shutdownDuringSend);

            LifecycleManager botManager = new LifecycleManager(
                    botConfig,
                    () -> botCandidate,
                    new LuckPermsHook(() -> false, uuid -> ""),
                    cfg -> new DiscordService(null, cfg, ignored -> mockJda, msg -> {}, msg -> {}),
                    cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                    Runnable::run,
                    () -> {},
                    () -> {},
                    msg -> {},
                    msg -> {},
                    () -> 100L);
            botManager.start();
            botManager.shutdown();
            botManager.shutdown();

            assertTrue(jdaShutdown.get());
            assertEquals(1, botMessages.size(), "BOT shutdown must deliver Server is offline embed once");
            assertEquals("Server is offline", botMessages.get(0).getEmbeds().get(0).getDescription());
            assertEquals(List.of(false), shutdownDuringSend,
                    "Server is offline embed must complete before jda.shutdownNow() runs");
        } finally {
            botExecutor.shutdownNow();
        }
    }

    @Test
    void botShutdownWhenDisconnectedDoesNotBlockMainThread() {
        ConfigManager botConfig = new ConfigManager(null);
        ConfigManager.Candidate botCandidate = new ConfigManager.Candidate(
                createServerEventsSettings(IntegrationMode.BOT, IntegrationMode.BOT, "", false, true),
                List.of());
        botConfig.commit(botCandidate);

        List<net.dv8tion.jda.api.utils.messages.MessageCreateData> botMessages = new ArrayList<>();
        net.dv8tion.jda.api.JDA connectingJda = createServerEventMockJda(
                net.dv8tion.jda.api.JDA.Status.CONNECTING_TO_WEBSOCKET, botMessages, null, null, null);

        LifecycleManager botManager = new LifecycleManager(
                botConfig,
                () -> botCandidate,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, ignored -> connectingJda, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);

        botManager.start();
        long startNanos = System.nanoTime();
        botManager.shutdown();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(elapsedMs < 200L, "Disconnected BOT shutdown must not block: " + elapsedMs + "ms");
        assertTrue(botMessages.isEmpty());
    }

    @Test
    void hybridWebhookStartupDeliversServerStartViaWebhookAndReloadNeverDuplicates() {
        List<String> executedWebhookBodies = new ArrayList<>();
        Call.Factory captureFactory = request -> new Call() {
            @Override public Request request() { return request; }
            @Override public Response execute() throws java.io.IOException {
                okio.Buffer buffer = new okio.Buffer();
                if (request.body() != null) {
                    request.body().writeTo(buffer);
                }
                executedWebhookBodies.add(buffer.readUtf8());
                return new Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body(ResponseBody.create("", MediaType.get("application/json")))
                        .build();
            }
            @Override public void enqueue(Callback responseCallback) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };

        ConfigManager config = new ConfigManager(null);
        ConfigManager.Candidate candidate = new ConfigManager.Candidate(
                createServerEventsSettings(
                        IntegrationMode.HYBRID,
                        IntegrationMode.WEBHOOK,
                        "https://discord.com/api/webhooks/123456789012345678/mock-token",
                        true, true),
                List.of());
        config.commit(candidate);

        List<net.dv8tion.jda.api.utils.messages.MessageCreateData> botMessages = new ArrayList<>();
        net.dv8tion.jda.api.JDA mockJda = createServerEventMockJda(
                net.dv8tion.jda.api.JDA.Status.CONNECTED, botMessages, null, null, null);

        LifecycleManager manager = new LifecycleManager(
                config,
                () -> candidate,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, ignored -> mockJda, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, captureFactory, msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);

        manager.start();
        AtomicReference<ReloadResult> reloadRes = new AtomicReference<>();
        manager.reload(reloadRes::set);
        assertTrue(reloadRes.get().successful());

        manager.shutdown();

        assertEquals(2, executedWebhookBodies.size(),
                "HYBRID WEBHOOK delivery must send exactly 1 online on start + 1 offline on shutdown");
        assertTrue(executedWebhookBodies.get(0).contains("Server is online"));
        assertTrue(executedWebhookBodies.get(1).contains("Server is offline"));
        assertTrue(botMessages.isEmpty(), "BOT channel must not receive duplicate server events when HYBRID delivers via WEBHOOK");
    }

    @Test
    void botToWebhookReloadPreservesShutdownNotificationTargetAndOrder() {
        List<String> executedWebhookBodies = new ArrayList<>();
        Call.Factory captureFactory = request -> new Call() {
            @Override public Request request() { return request; }
            @Override public Response execute() throws java.io.IOException {
                okio.Buffer buffer = new okio.Buffer();
                if (request.body() != null) {
                    request.body().writeTo(buffer);
                }
                executedWebhookBodies.add(buffer.readUtf8());
                return new Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body(ResponseBody.create("", MediaType.get("application/json")))
                        .build();
            }
            @Override public void enqueue(Callback responseCallback) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };

        ConfigManager.Candidate botStartCandidate = new ConfigManager.Candidate(
                createServerEventsSettings(IntegrationMode.BOT, IntegrationMode.BOT, "", true, true),
                List.of());
        ConfigManager.Candidate webhookReloadCandidate = new ConfigManager.Candidate(
                createServerEventsSettings(
                        IntegrationMode.WEBHOOK,
                        IntegrationMode.WEBHOOK,
                        "https://discord.com/api/webhooks/123456789012345678/mock-token",
                        true, true),
                List.of());

        AtomicReference<ConfigManager.Candidate> candidateRef = new AtomicReference<>(botStartCandidate);
        ConfigManager config = new ConfigManager(null);
        config.commit(botStartCandidate);

        List<net.dv8tion.jda.api.utils.messages.MessageCreateData> botMessages = new ArrayList<>();
        net.dv8tion.jda.api.JDA mockJda = createServerEventMockJda(
                net.dv8tion.jda.api.JDA.Status.CONNECTED, botMessages, null, null, null);

        LifecycleManager manager = new LifecycleManager(
                config,
                candidateRef::get,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, ignored -> mockJda, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, captureFactory, msg -> {}, msg -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);

        manager.start();
        assertEquals(1, botMessages.size());
        assertEquals("Server is online", botMessages.get(0).getEmbeds().get(0).getDescription());

        // Reload BOT -> WEBHOOK, then shutdown
        candidateRef.set(webhookReloadCandidate);
        AtomicReference<ReloadResult> reloadRes = new AtomicReference<>();
        manager.reload(reloadRes::set);
        assertTrue(reloadRes.get().successful());

        manager.shutdown();

        assertEquals(1, botMessages.size(), "BOT must not send duplicate online/offline after reload to WEBHOOK");
        assertEquals(1, executedWebhookBodies.size(), "Post-reload WEBHOOK must deliver Server is offline");
        assertTrue(executedWebhookBodies.get(0).contains("Server is offline"));
    }

    @Test
    void shutdownDuringPartialBotStartupSuppressesLateServerStartNotification() {
        ConfigManager config = new ConfigManager(null);
        ConfigManager.Candidate candidate = new ConfigManager.Candidate(
                createServerEventsSettings(IntegrationMode.BOT, IntegrationMode.BOT, "", true, true),
                List.of());
        config.commit(candidate);

        List<net.dv8tion.jda.api.utils.messages.MessageCreateData> botMessages = new ArrayList<>();
        net.dv8tion.jda.api.JDA mockJda = createServerEventMockJda(
                net.dv8tion.jda.api.JDA.Status.CONNECTED, botMessages, null, null, null);
        List<Runnable> deferredAsyncTasks = new ArrayList<>();

        LifecycleManager manager = new LifecycleManager(
                config,
                () -> candidate,
                new LuckPermsHook(() -> false, uuid -> ""),
                cfg -> new DiscordService(null, cfg, ignored -> mockJda, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}),
                deferredAsyncTasks::add,
                () -> {},
                () -> {},
                msg -> {},
                msg -> {},
                () -> 100L);

        manager.start();
        assertEquals(1, deferredAsyncTasks.size());

        // Shutdown arrives before async Discord startup executes
        manager.shutdown();
        assertTrue(manager.isStopping());

        // Execute deferred startup task now; no late Server is online notification may fire
        deferredAsyncTasks.get(0).run();
        assertTrue(botMessages.isEmpty(), "Partial startup interrupted by shutdown must not emit Server is online");
    }
>>>>>>> origin/main
}
