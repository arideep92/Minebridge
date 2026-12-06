package com.minebridge.lifecycle;

<<<<<<< HEAD
import com.minebridge.MineBridgePlugin;
=======
>>>>>>> origin/main
import com.minebridge.command.MineBridgeStatus;
import com.minebridge.config.ConfigManager;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.IntegrationMode;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
<<<<<<< HEAD
=======
import com.minebridge.hook.ChatMetadataService;
>>>>>>> origin/main
import com.minebridge.hook.LuckPermsHook;
import com.minebridge.listener.ChatListener;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Manages the lifecycle of MineBridge integrations (BOT and WEBHOOK modes).
 * Handles startup, shutdown, mode transitions on reload, and mode-aware status reporting.
 */
public final class LifecycleManager {

<<<<<<< HEAD
    private final MineBridgePlugin plugin;
    private final ConfigManager configManager;
    private final Supplier<ConfigManager.Candidate> candidateSupplier;
    private final LuckPermsHook luckPermsHook;
=======
    private final ConfigManager configManager;
    private final Supplier<ConfigManager.Candidate> candidateSupplier;
    private final ChatMetadataService chatMetadataService;
>>>>>>> origin/main
    private final Function<ConfigManager, DiscordService> discordServiceFactory;
    private final Function<ConfigManager, WebhookService> webhookServiceFactory;
    private final Consumer<Runnable> asyncRunner;
    private final Runnable botSchedulerStarter;
    private final Runnable botSchedulerCanceler;
    private final Consumer<String> infoLogger;
    private final Consumer<String> warningLogger;
    private final LongSupplier uptimeSupplier;

    private final AtomicBoolean stopping = new AtomicBoolean(false);
<<<<<<< HEAD
=======
    private final AtomicBoolean serverStartedNotificationSent = new AtomicBoolean(false);
>>>>>>> origin/main
    private volatile DiscordService discordService;
    private volatile WebhookService webhookService;
    private volatile DiscordEventNotifier eventNotifier;
    private volatile ChatListener chatListener;

    public LifecycleManager(
            ConfigManager configManager,
            LuckPermsHook luckPermsHook,
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
        this(
<<<<<<< HEAD
                null,
                configManager,
                null,
                luckPermsHook,
=======
                configManager,
                null,
                new ChatMetadataService(luckPermsHook, null, null, null, null),
>>>>>>> origin/main
                discordServiceFactory,
                webhookServiceFactory,
                asyncRunner,
                botSchedulerStarter,
                botSchedulerCanceler,
                infoLogger,
                warningLogger,
                uptimeSupplier);
    }

    public LifecycleManager(
<<<<<<< HEAD
            MineBridgePlugin plugin,
            ConfigManager configManager,
            LuckPermsHook luckPermsHook,
=======
            ConfigManager configManager,
            ChatMetadataService chatMetadataService,
>>>>>>> origin/main
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
        this(
<<<<<<< HEAD
                plugin,
                configManager,
                null,
                luckPermsHook,
=======
                configManager,
                null,
                chatMetadataService,
>>>>>>> origin/main
                discordServiceFactory,
                webhookServiceFactory,
                asyncRunner,
                botSchedulerStarter,
                botSchedulerCanceler,
                infoLogger,
                warningLogger,
                uptimeSupplier);
    }

    public LifecycleManager(
            ConfigManager configManager,
            Supplier<ConfigManager.Candidate> candidateSupplier,
            LuckPermsHook luckPermsHook,
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
        this(
<<<<<<< HEAD
                null,
                configManager,
                candidateSupplier,
                luckPermsHook,
=======
                configManager,
                candidateSupplier,
                new ChatMetadataService(luckPermsHook, null, null, null, null),
>>>>>>> origin/main
                discordServiceFactory,
                webhookServiceFactory,
                asyncRunner,
                botSchedulerStarter,
                botSchedulerCanceler,
                infoLogger,
                warningLogger,
                uptimeSupplier);
    }

    public LifecycleManager(
<<<<<<< HEAD
            MineBridgePlugin plugin,
            ConfigManager configManager,
            Supplier<ConfigManager.Candidate> candidateSupplier,
            LuckPermsHook luckPermsHook,
=======
            ConfigManager configManager,
            Supplier<ConfigManager.Candidate> candidateSupplier,
            ChatMetadataService chatMetadataService,
>>>>>>> origin/main
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
<<<<<<< HEAD
        this.plugin = plugin;
=======
>>>>>>> origin/main
        this.configManager = configManager;
        this.candidateSupplier = candidateSupplier != null
                ? candidateSupplier
                : () -> {
                    if (configManager != null) {
                        try {
                            return configManager.loadCandidate();
<<<<<<< HEAD
                        } catch (Throwable ignored) {
                            return new ConfigManager.Candidate(configManager.currentSettings(), List.of());
=======
                        } catch (Throwable t) {
                            com.minebridge.hook.HookUtil.checkFatal(t);
                            warningLogger.accept("Error loading configuration candidate: "
                                    + t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : ""));
                            return new ConfigManager.Candidate(configManager.currentSettings(), List.of("Failed to load configuration: " + t.getMessage()));
>>>>>>> origin/main
                        }
                    }
                    return null;
                };
<<<<<<< HEAD
        this.luckPermsHook = luckPermsHook != null ? luckPermsHook : new LuckPermsHook();
=======
        this.warningLogger = warningLogger != null ? warningLogger : msg -> {};
        this.uptimeSupplier = uptimeSupplier != null ? uptimeSupplier : () -> 0L;
        this.chatMetadataService = chatMetadataService != null ? chatMetadataService : new ChatMetadataService(this.warningLogger);
>>>>>>> origin/main
        this.discordServiceFactory = discordServiceFactory;
        this.webhookServiceFactory = webhookServiceFactory;
        this.asyncRunner = asyncRunner != null ? asyncRunner : Runnable::run;
        this.botSchedulerStarter = botSchedulerStarter != null ? botSchedulerStarter : () -> {};
        this.botSchedulerCanceler = botSchedulerCanceler != null ? botSchedulerCanceler : () -> {};
        this.infoLogger = infoLogger != null ? infoLogger : msg -> {};
<<<<<<< HEAD
        this.warningLogger = warningLogger != null ? warningLogger : msg -> {};
        this.uptimeSupplier = uptimeSupplier != null ? uptimeSupplier : () -> 0L;
=======
>>>>>>> origin/main
    }

    public synchronized void start() {
        if (stopping.get()) {
            return;
        }

        ConfigManager.Candidate initial = candidateSupplier != null ? candidateSupplier.get() : null;
        if (initial == null) {
<<<<<<< HEAD
            return;
        }
        if (initial.valid()) {
            configManager.commit(initial);
            if (initial.settings().mode() == IntegrationMode.WEBHOOK) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.start();
                discordService = null;
                infoLogger.accept("MineBridge started in WEBHOOK mode.");
            } else {
                discordService = discordServiceFactory.apply(configManager);
                webhookService = null;
                asyncRunner.accept(() -> discordService.start());
=======
            warningLogger.accept("MineBridge configuration is null.");
            if (eventNotifier == null) {
                eventNotifier = new DiscordEventNotifier(discordService, webhookService, configManager);
            }
            if (chatListener == null) {
                chatListener = new ChatListener(null, discordService, webhookService, configManager, chatMetadataService);
            }
            return;
        }
        if (initial.valid() && initial.settings() != null) {
            if (configManager != null) {
                configManager.commit(initial);
            }
            if (initial.settings().mode() == IntegrationMode.WEBHOOK) {
                webhookService = webhookServiceFactory.apply(configManager);
                discordService = null;
                ensureListenersInitialized();
                webhookService.start();
                infoLogger.accept("MineBridge started in WEBHOOK mode.");
            } else if (initial.settings().mode() == IntegrationMode.HYBRID) {
                webhookService = webhookServiceFactory.apply(configManager);
                discordService = discordServiceFactory.apply(configManager);
                final DiscordService targetDiscord = discordService;
                ensureListenersInitialized();
                webhookService.start();
                asyncRunner.accept(() -> targetDiscord.start(result -> {
                    if (!stopping.get() && result != null && result.successful()) {
                        if (initial.settings().hybrid().eventDelivery() == IntegrationMode.BOT) {
                            sendServerStartIfNeeded();
                        }
                    }
                }));
                botSchedulerStarter.run();
                infoLogger.accept("MineBridge started in HYBRID mode.");
            } else {
                discordService = discordServiceFactory.apply(configManager);
                final DiscordService targetDiscord = discordService;
                webhookService = null;
                ensureListenersInitialized();
                asyncRunner.accept(() -> targetDiscord.start(result -> {
                    if (!stopping.get() && result != null && result.successful()) {
                        sendServerStartIfNeeded();
                    }
                }));
>>>>>>> origin/main
                botSchedulerStarter.run();
                infoLogger.accept("MineBridge started in BOT mode.");
            }
        } else {
            initial.errors().forEach(err -> warningLogger.accept("MineBridge configuration: " + err));
<<<<<<< HEAD
            if (initial.settings().mode() == IntegrationMode.WEBHOOK) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.markConfigurationInvalid();
=======
            warningLogger.accept("MineBridge started without a valid Discord configuration (e.g. missing Discord token). Discord integration is disabled until a valid configuration is provided via /mb reload.");
            IntegrationMode mode = initial.settings() != null ? initial.settings().mode()
                    : (configManager != null && configManager.currentSettings() != null ? configManager.currentSettings().mode() : IntegrationMode.BOT);
            if (mode == IntegrationMode.WEBHOOK) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.markConfigurationInvalid();
            } else if (mode == IntegrationMode.HYBRID) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.markConfigurationInvalid();
                discordService = discordServiceFactory.apply(configManager);
                discordService.markConfigurationInvalid();
>>>>>>> origin/main
            } else {
                discordService = discordServiceFactory.apply(configManager);
                discordService.markConfigurationInvalid();
            }
<<<<<<< HEAD
        }

=======
            ensureListenersInitialized();
        }

        if (initial.valid() && initial.settings() != null) {
            if (initial.settings().mode() == IntegrationMode.WEBHOOK
                    || (initial.settings().mode() == IntegrationMode.HYBRID
                            && initial.settings().hybrid().eventDelivery() == IntegrationMode.WEBHOOK)) {
                sendServerStartIfNeeded();
            }
        }
    }

    private void ensureListenersInitialized() {
>>>>>>> origin/main
        if (eventNotifier == null) {
            eventNotifier = new DiscordEventNotifier(discordService, webhookService, configManager);
        } else {
            eventNotifier.updateServices(discordService, webhookService);
        }

        if (chatListener == null) {
<<<<<<< HEAD
            chatListener = new ChatListener(plugin, discordService, webhookService, configManager, luckPermsHook);
=======
            chatListener = new ChatListener(null, discordService, webhookService, configManager, chatMetadataService);
>>>>>>> origin/main
        } else {
            chatListener.updateServices(discordService, webhookService);
        }
    }

<<<<<<< HEAD
=======
    private void sendServerStartIfNeeded() {
        if (!stopping.get() && eventNotifier != null && serverStartedNotificationSent.compareAndSet(false, true)) {
            eventNotifier.sendServerStart();
        }
    }

>>>>>>> origin/main
    public synchronized void reload(Consumer<ReloadResult> callback) {
        if (stopping.get()) {
            if (callback != null) {
                callback.accept(new ReloadResult(false, "MineBridge is shutting down."));
            }
            return;
        }

        ConfigManager.Candidate candidate = candidateSupplier != null ? candidateSupplier.get() : null;
<<<<<<< HEAD
        if (candidate == null || !candidate.valid()) {
            List<String> errors = candidate != null ? candidate.errors() : List.of("Configuration is null");
=======
        if (candidate == null || !candidate.valid() || candidate.settings() == null) {
            List<String> errors = candidate != null && !candidate.errors().isEmpty()
                    ? candidate.errors()
                    : List.of("Configuration is null");
>>>>>>> origin/main
            errors.forEach(err -> warningLogger.accept("MineBridge configuration: " + err));
            if (discordService != null) {
                long req = discordService.beginReloadRequest();
                discordService.finishReloadRequest(req, "INVALID_CONFIGURATION");
            }
<<<<<<< HEAD
=======
            if (webhookService != null) {
                webhookService.markConfigurationInvalid();
            }
>>>>>>> origin/main
            if (callback != null) {
                callback.accept(new ReloadResult(false, String.join(" ", errors)));
            }
            return;
        }

<<<<<<< HEAD
        IntegrationMode currentMode = configManager.currentSettings().mode();
        IntegrationMode targetMode = candidate.settings().mode();

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.BOT) {
            if (discordService != null) {
                long requestId = discordService.beginReloadRequest();
                asyncRunner.accept(() -> discordService.reload(requestId, candidate, result -> {
                    if (callback != null) {
                        callback.accept(result);
                    }
                }));
            } else {
                configManager.commit(candidate);
                discordService = discordServiceFactory.apply(configManager);
                eventNotifier.updateServices(discordService, null);
                chatListener.updateServices(discordService, null);
                botSchedulerStarter.run();
                asyncRunner.accept(() -> discordService.start(result -> {
                    if (callback != null) {
                        callback.accept(result);
                    }
                }));
            }
=======
        IntegrationMode currentMode = resolveCurrentMode();
        IntegrationMode targetMode = candidate.settings().mode();

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.BOT) {
            botSchedulerStarter.run();
            reloadOrStartDiscord(candidate, null, false, callback, null);
>>>>>>> origin/main
            return;
        }

        if (currentMode == IntegrationMode.WEBHOOK && targetMode == IntegrationMode.WEBHOOK) {
<<<<<<< HEAD
            configManager.commit(candidate);
            if (webhookService == null) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.start();
            }
            eventNotifier.updateServices(null, webhookService);
            chatListener.updateServices(null, webhookService);
            if (callback != null) {
                callback.accept(new ReloadResult(true, "Discord Webhook configuration reloaded successfully."));
            }
=======
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            updateListeners(null, activeWebhook);
            notifyReload(callback, true, "Discord Webhook configuration reloaded successfully.");
            return;
        }

        if (currentMode == IntegrationMode.HYBRID && targetMode == IntegrationMode.HYBRID) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            botSchedulerStarter.run();
            reloadOrStartDiscord(candidate, activeWebhook, true, callback, null);
            return;
        }

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.HYBRID) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            botSchedulerStarter.run();
            reloadOrStartDiscord(candidate, activeWebhook, true, callback,
                    "Switched integration mode from BOT to HYBRID.");
            return;
        }

        if (currentMode == IntegrationMode.WEBHOOK && targetMode == IntegrationMode.HYBRID) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            stopDiscord();
            DiscordService targetDiscord = startNewDiscord(activeWebhook);
            botSchedulerStarter.run();
            infoLogger.accept("Switched integration mode from WEBHOOK to HYBRID.");
            asyncRunner.accept(() -> targetDiscord.start(result ->
                    notifyReload(callback, result != null && result.successful(),
                            "Switched integration mode from WEBHOOK to HYBRID.")));
            return;
        }

        if (currentMode == IntegrationMode.HYBRID && targetMode == IntegrationMode.BOT) {
            stopWebhook();
            commitCandidate(candidate);
            botSchedulerStarter.run();
            reloadOrStartDiscord(candidate, null, true, callback,
                    "Switched integration mode from HYBRID to BOT.");
            return;
        }

        if (currentMode == IntegrationMode.HYBRID && targetMode == IntegrationMode.WEBHOOK) {
            switchToWebhook(candidate, "Switched integration mode from HYBRID to WEBHOOK.", false, callback);
>>>>>>> origin/main
            return;
        }

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.WEBHOOK) {
<<<<<<< HEAD
            botSchedulerCanceler.run();
            if (discordService != null) {
                discordService.stop();
                discordService = null;
            }
            configManager.commit(candidate);
            webhookService = webhookServiceFactory.apply(configManager);
            webhookService.start();
            eventNotifier.updateServices(null, webhookService);
            chatListener.updateServices(null, webhookService);
            infoLogger.accept("Switched integration mode from BOT to WEBHOOK.");
            if (callback != null) {
                callback.accept(new ReloadResult(true, "Switched integration mode from BOT to WEBHOOK."));
            }
=======
            switchToWebhook(candidate, "Switched integration mode from BOT to WEBHOOK.", true, callback);
>>>>>>> origin/main
            return;
        }

        if (currentMode == IntegrationMode.WEBHOOK && targetMode == IntegrationMode.BOT) {
<<<<<<< HEAD
            if (webhookService != null) {
                webhookService.stop();
                webhookService = null;
            }
            configManager.commit(candidate);
            discordService = discordServiceFactory.apply(configManager);
            eventNotifier.updateServices(discordService, null);
            chatListener.updateServices(discordService, null);
            botSchedulerStarter.run();
            infoLogger.accept("Switched integration mode from WEBHOOK to BOT.");
            asyncRunner.accept(() -> discordService.start(result -> {
=======
            stopWebhook();
            stopDiscord();
            commitCandidate(candidate);
            DiscordService targetDiscord = startNewDiscord(null);
            botSchedulerStarter.run();
            infoLogger.accept("Switched integration mode from WEBHOOK to BOT.");
            asyncRunner.accept(() -> targetDiscord.start(result -> {
>>>>>>> origin/main
                if (callback != null) {
                    callback.accept(result);
                }
            }));
        }
    }

<<<<<<< HEAD
=======
    private IntegrationMode resolveCurrentMode() {
        if (webhookService != null && discordService != null) {
            return IntegrationMode.HYBRID;
        }
        if (webhookService != null) {
            return IntegrationMode.WEBHOOK;
        }
        if (discordService != null) {
            return IntegrationMode.BOT;
        }
        if (configManager != null && configManager.currentSettings() != null) {
            return configManager.currentSettings().mode();
        }
        return IntegrationMode.BOT;
    }

    private void commitCandidate(ConfigManager.Candidate candidate) {
        if (configManager != null) {
            configManager.commit(candidate);
        }
    }

    private WebhookService ensureWebhookStarted() {
        if (webhookService == null || webhookService.isStopping()) {
            webhookService = webhookServiceFactory.apply(configManager);
        }
        webhookService.start();
        return webhookService;
    }

    private void stopWebhook() {
        if (webhookService != null) {
            webhookService.stop();
            webhookService = null;
        }
    }

    private void stopDiscord() {
        if (discordService != null) {
            discordService.stop();
            discordService = null;
        }
    }

    private DiscordService startNewDiscord(WebhookService activeWebhook) {
        discordService = discordServiceFactory.apply(configManager);
        DiscordService targetDiscord = discordService;
        updateListeners(targetDiscord, activeWebhook);
        return targetDiscord;
    }

    private void updateListeners(DiscordService targetDiscord, WebhookService targetWebhook) {
        if (eventNotifier != null) {
            eventNotifier.updateServices(targetDiscord, targetWebhook);
        }
        if (chatListener != null) {
            chatListener.updateServices(targetDiscord, targetWebhook);
        }
    }

    private void switchToWebhook(
            ConfigManager.Candidate candidate,
            String switchMessage,
            boolean forceNewWebhook,
            Consumer<ReloadResult> callback) {
        botSchedulerCanceler.run();
        stopDiscord();
        if (forceNewWebhook) {
            stopWebhook();
        }
        commitCandidate(candidate);
        WebhookService activeWebhook = ensureWebhookStarted();
        updateListeners(null, activeWebhook);
        infoLogger.accept(switchMessage);
        notifyReload(callback, true, switchMessage);
    }

    private void reloadOrStartDiscord(
            ConfigManager.Candidate candidate,
            WebhookService activeWebhook,
            boolean updateListenersOnReload,
            Consumer<ReloadResult> callback,
            String transitionMessage) {
        if (discordService != null && !discordService.isStopping()) {
            final DiscordService targetDiscord = discordService;
            long requestId = targetDiscord.beginReloadRequest();
            asyncRunner.accept(() -> targetDiscord.reload(requestId, candidate, result -> {
                if (updateListenersOnReload) {
                    updateListeners(discordService, webhookService);
                }
                if (transitionMessage != null) {
                    infoLogger.accept(transitionMessage);
                    notifyReload(callback, result != null && result.successful(), transitionMessage);
                } else if (callback != null) {
                    callback.accept(result);
                }
            }));
            return;
        }
        stopDiscord();
        if (activeWebhook == null) {
            commitCandidate(candidate);
        }
        DiscordService targetDiscord = startNewDiscord(activeWebhook);
        if (transitionMessage != null) {
            infoLogger.accept(transitionMessage);
        }
        asyncRunner.accept(() -> targetDiscord.start(result -> {
            if (transitionMessage != null) {
                notifyReload(callback, result != null && result.successful(), transitionMessage);
            } else if (callback != null) {
                callback.accept(result);
            }
        }));
    }

    private static void notifyReload(
            Consumer<ReloadResult> callback, boolean successful, String message) {
        if (callback != null) {
            callback.accept(new ReloadResult(successful, message));
        }
    }

>>>>>>> origin/main
    public synchronized void shutdown() {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }

<<<<<<< HEAD
=======
        if (eventNotifier != null) {
            eventNotifier.sendServerStop();
        }

>>>>>>> origin/main
        botSchedulerCanceler.run();

        if (discordService != null) {
            discordService.stop();
            discordService = null;
        }
        if (webhookService != null) {
            webhookService.stop();
            webhookService = null;
        }

        if (eventNotifier != null) {
            eventNotifier.updateServices(null, null);
        }
        if (chatListener != null) {
            chatListener.updateServices(null, null);
<<<<<<< HEAD
=======
            if (chatListener.getSkinAvatarService() != null) {
                chatListener.getSkinAvatarService().clear();
            }
>>>>>>> origin/main
        }

        infoLogger.accept("MineBridge integration stopped.");
    }

    public MineBridgeStatus getStatus() {
<<<<<<< HEAD
        ConfigManager.Settings settings = configManager.currentSettings();
        IntegrationMode mode = settings.mode();
        boolean luckPermsAvailable = luckPermsHook != null && luckPermsHook.isAvailable();
        long uptime = uptimeSupplier.getAsLong();

        if (mode == IntegrationMode.WEBHOOK) {
            if (webhookService != null) {
                return webhookService.getStatus(
                        uptime,
                        configManager.chatEnabled(),
                        configManager.eventsEnabled(),
=======
        ConfigManager.Settings settings = configManager != null ? configManager.currentSettings() : null;
        IntegrationMode mode = settings != null ? settings.mode() : IntegrationMode.BOT;
        boolean luckPermsAvailable = chatMetadataService != null && chatMetadataService.isLuckPermsAvailable();
        long uptime = uptimeSupplier.getAsLong();
        boolean chatEnabled = configManager != null && configManager.chatEnabled();
        boolean eventsEnabled = configManager != null && configManager.eventsEnabled();

        if (mode == IntegrationMode.HYBRID) {
            MineBridgeStatus botStatus = discordService != null ? discordService.getStatus(uptime) : null;
            MineBridgeStatus webStatus = webhookService != null ? webhookService.getStatus(uptime, chatEnabled, eventsEnabled, luckPermsAvailable) : null;

            String botState = botStatus != null ? botStatus.discordState() : "NOT_STARTED";
            boolean channelAvailable = botStatus != null && botStatus.channelAvailable();
            String webhookState = webStatus != null ? webStatus.discordState() : "NOT_STARTED";
            boolean webhookValid = webStatus != null && webStatus.channelAvailable();

            int queueSize = (webStatus != null ? webStatus.outgoingQueueSize() : 0) + (botStatus != null ? botStatus.outgoingQueueSize() : 0);
            int queueCap = webStatus != null ? webStatus.outgoingQueueCapacity() : (botStatus != null ? botStatus.outgoingQueueCapacity() : 100);
            long queueDropped = (webStatus != null ? webStatus.outgoingDropped() : 0L) + (botStatus != null ? botStatus.outgoingDropped() : 0L);

            return new MineBridgeStatus(
                    IntegrationMode.HYBRID,
                    botState,
                    channelAvailable,
                    queueSize,
                    queueCap,
                    uptime,
                    chatEnabled,
                    eventsEnabled,
                    queueDropped,
                    luckPermsAvailable,
                    webhookState,
                    webhookValid);
        } else if (mode == IntegrationMode.WEBHOOK) {
            if (webhookService != null) {
                return webhookService.getStatus(
                        uptime,
                        chatEnabled,
                        eventsEnabled,
>>>>>>> origin/main
                        luckPermsAvailable);
            }
            return new MineBridgeStatus(
                    IntegrationMode.WEBHOOK,
                    "NOT_STARTED",
                    false,
                    0,
                    100,
                    uptime,
<<<<<<< HEAD
                    configManager.chatEnabled(),
                    configManager.eventsEnabled(),
=======
                    chatEnabled,
                    eventsEnabled,
>>>>>>> origin/main
                    0L,
                    luckPermsAvailable);
        } else {
            if (discordService != null) {
                MineBridgeStatus botStatus = discordService.getStatus(uptime);
                return new MineBridgeStatus(
                        IntegrationMode.BOT,
                        botStatus.discordState(),
                        botStatus.channelAvailable(),
                        botStatus.outgoingQueueSize(),
                        botStatus.outgoingQueueCapacity(),
                        uptime,
                        botStatus.chatRelayEnabled(),
                        botStatus.joinLeaveNotificationsEnabled(),
                        botStatus.outgoingDropped(),
                        luckPermsAvailable);
            }
            return new MineBridgeStatus(
                    IntegrationMode.BOT,
                    "NOT_STARTED",
                    false,
                    0,
                    100,
                    uptime,
<<<<<<< HEAD
                    configManager.chatEnabled(),
                    configManager.eventsEnabled(),
=======
                    chatEnabled,
                    eventsEnabled,
>>>>>>> origin/main
                    0L,
                    luckPermsAvailable);
        }
    }

    public DiscordService getDiscordService() {
        return discordService;
    }

    public WebhookService getWebhookService() {
        return webhookService;
    }

    public DiscordEventNotifier getEventNotifier() {
        return eventNotifier;
    }

    public ChatListener getChatListener() {
        return chatListener;
    }

    public LuckPermsHook getLuckPermsHook() {
<<<<<<< HEAD
        return luckPermsHook;
=======
        return chatMetadataService != null ? chatMetadataService.getLuckPermsHook() : null;
    }

    public ChatMetadataService getChatMetadataService() {
        return chatMetadataService;
>>>>>>> origin/main
    }

    public boolean isStopping() {
        return stopping.get();
    }
}
