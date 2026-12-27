package com.minebridge.lifecycle;

import com.minebridge.MineBridgePlugin;
import com.minebridge.command.MineBridgeStatus;
import com.minebridge.config.ConfigManager;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.IntegrationMode;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.ChatMetadataService;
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

    private final MineBridgePlugin plugin;
    private final ConfigManager configManager;
    private final Supplier<ConfigManager.Candidate> candidateSupplier;
    private final ChatMetadataService chatMetadataService;
    private final Function<ConfigManager, DiscordService> discordServiceFactory;
    private final Function<ConfigManager, WebhookService> webhookServiceFactory;
    private final Consumer<Runnable> asyncRunner;
    private final Runnable botSchedulerStarter;
    private final Runnable botSchedulerCanceler;
    private final Consumer<String> infoLogger;
    private final Consumer<String> warningLogger;
    private final LongSupplier uptimeSupplier;

    private final AtomicBoolean stopping = new AtomicBoolean(false);
    private final AtomicBoolean serverStartedNotificationSent = new AtomicBoolean(false);
    private volatile DiscordService discordService;
    private volatile WebhookService webhookService;
    private volatile DiscordEventNotifier eventNotifier;
    private volatile ChatListener chatListener;
    private volatile CommandSubsystem commandSubsystem;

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
                null,
                configManager,
                null,
                luckPermsHook,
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
            MineBridgePlugin plugin,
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
                plugin,
                configManager,
                null,
                new ChatMetadataService(luckPermsHook, null, null, null, null),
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
            ChatMetadataService chatMetadataService,
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
        this(
                null,
                configManager,
                null,
                chatMetadataService,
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
                null,
                configManager,
                candidateSupplier,
                new ChatMetadataService(luckPermsHook, null, null, null, null),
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
            MineBridgePlugin plugin,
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
                plugin,
                configManager,
                candidateSupplier,
                new ChatMetadataService(luckPermsHook, null, null, null, null),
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
            ChatMetadataService chatMetadataService,
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
        this(
                null,
                configManager,
                candidateSupplier,
                chatMetadataService,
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
            MineBridgePlugin plugin,
            ConfigManager configManager,
            Supplier<ConfigManager.Candidate> candidateSupplier,
            ChatMetadataService chatMetadataService,
            Function<ConfigManager, DiscordService> discordServiceFactory,
            Function<ConfigManager, WebhookService> webhookServiceFactory,
            Consumer<Runnable> asyncRunner,
            Runnable botSchedulerStarter,
            Runnable botSchedulerCanceler,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            LongSupplier uptimeSupplier) {
        this.plugin = plugin;
        this.configManager = configManager;
        this.candidateSupplier = candidateSupplier != null
                ? candidateSupplier
                : () -> {
                    if (configManager != null) {
                        try {
                            return configManager.loadCandidate();
                        } catch (Throwable t) {
                            com.minebridge.hook.HookUtil.checkFatal(t);
                            warningLogger.accept("Error loading configuration candidate: "
                                    + t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : ""));
                            return new ConfigManager.Candidate(configManager.currentSettings(), List.of("Failed to load configuration: " + t.getMessage()));
                        }
                    }
                    return null;
                };
        this.warningLogger = warningLogger != null ? warningLogger : msg -> {};
        this.uptimeSupplier = uptimeSupplier != null ? uptimeSupplier : () -> 0L;
        this.chatMetadataService = chatMetadataService != null ? chatMetadataService : new ChatMetadataService(this.warningLogger);
        this.discordServiceFactory = discordServiceFactory;
        this.webhookServiceFactory = webhookServiceFactory;
        this.asyncRunner = asyncRunner != null ? asyncRunner : Runnable::run;
        this.botSchedulerStarter = botSchedulerStarter != null ? botSchedulerStarter : () -> {};
        this.botSchedulerCanceler = botSchedulerCanceler != null ? botSchedulerCanceler : () -> {};
        this.infoLogger = infoLogger != null ? infoLogger : msg -> {};
    }

    public void setCommandSubsystem(CommandSubsystem commandSubsystem) {
        this.commandSubsystem = commandSubsystem;
        DiscordService currentDiscord = this.discordService;
        if (currentDiscord != null) {
            currentDiscord.setCommandSubsystem(commandSubsystem);
        }
    }

    private DiscordService createDiscordService() {
        DiscordService service = discordServiceFactory.apply(configManager);
        if (service != null && commandSubsystem != null) {
            service.setCommandSubsystem(commandSubsystem);
        }
        return service;
    }

    public synchronized void start() {
        if (stopping.get()) {
            return;
        }

        ConfigManager.Candidate initial = candidateSupplier != null ? candidateSupplier.get() : null;
        if (initial == null) {
            warningLogger.accept("MineBridge configuration is null.");
            if (eventNotifier == null) {
                eventNotifier = new DiscordEventNotifier(discordService, webhookService, configManager);
            }
            if (chatListener == null) {
                chatListener = new ChatListener(plugin, discordService, webhookService, configManager, chatMetadataService);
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
                discordService = createDiscordService();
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
                discordService = createDiscordService();
                final DiscordService targetDiscord = discordService;
                webhookService = null;
                ensureListenersInitialized();
                asyncRunner.accept(() -> targetDiscord.start(result -> {
                    if (!stopping.get() && result != null && result.successful()) {
                        sendServerStartIfNeeded();
                    }
                }));
                botSchedulerStarter.run();
                infoLogger.accept("MineBridge started in BOT mode.");
            }
        } else {
            initial.errors().forEach(err -> warningLogger.accept("MineBridge configuration: " + err));
            warningLogger.accept("MineBridge started without a valid Discord configuration (e.g. missing Discord token). Discord integration is disabled until a valid configuration is provided via /mb reload.");
            IntegrationMode mode = initial.settings() != null ? initial.settings().mode()
                    : (configManager != null && configManager.currentSettings() != null ? configManager.currentSettings().mode() : IntegrationMode.BOT);
            if (mode == IntegrationMode.WEBHOOK) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.markConfigurationInvalid();
            } else if (mode == IntegrationMode.HYBRID) {
                webhookService = webhookServiceFactory.apply(configManager);
                webhookService.markConfigurationInvalid();
                discordService = createDiscordService();
                discordService.markConfigurationInvalid();
            } else {
                discordService = createDiscordService();
                discordService.markConfigurationInvalid();
            }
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
        if (eventNotifier == null) {
            eventNotifier = new DiscordEventNotifier(discordService, webhookService, configManager);
        } else {
            eventNotifier.updateServices(discordService, webhookService);
        }

        if (chatListener == null) {
            chatListener = new ChatListener(plugin, discordService, webhookService, configManager, chatMetadataService);
        } else {
            chatListener.updateServices(discordService, webhookService);
        }
    }

    private void sendServerStartIfNeeded() {
        if (!stopping.get() && eventNotifier != null && serverStartedNotificationSent.compareAndSet(false, true)) {
            eventNotifier.sendServerStart();
        }
    }

    public synchronized void reload(Consumer<ReloadResult> callback) {
        if (stopping.get()) {
            if (callback != null) {
                callback.accept(new ReloadResult(false, "MineBridge is shutting down."));
            }
            return;
        }

        ConfigManager.Candidate candidate = candidateSupplier != null ? candidateSupplier.get() : null;
        if (candidate == null || !candidate.valid() || candidate.settings() == null) {
            List<String> errors = candidate != null && !candidate.errors().isEmpty()
                    ? candidate.errors()
                    : List.of("Configuration is null");
            errors.forEach(err -> warningLogger.accept("MineBridge configuration: " + err));
            if (discordService != null) {
                long req = discordService.beginReloadRequest();
                discordService.finishReloadRequest(req, "INVALID_CONFIGURATION");
            }
            if (webhookService != null) {
                webhookService.markConfigurationInvalid();
            }
            if (callback != null) {
                callback.accept(new ReloadResult(false, String.join(" ", errors)));
            }
            return;
        }

        IntegrationMode currentMode = resolveCurrentMode();
        IntegrationMode targetMode = candidate.settings().mode();

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.BOT) {
            botSchedulerStarter.run();
            List<String> failedExts = reloadExtensionsIfActive();
            reloadOrStartDiscord(candidate, null, false, callback, null, failedExts);
            return;
        }

        if (currentMode == IntegrationMode.WEBHOOK && targetMode == IntegrationMode.WEBHOOK) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            updateListeners(null, activeWebhook);
            List<String> failedExts = reloadExtensionsIfActive();
            notifyReload(callback, failedExts.isEmpty(),
                    appendExtensionFailures("Discord Webhook configuration reloaded successfully.", failedExts));
            return;
        }

        if (currentMode == IntegrationMode.HYBRID && targetMode == IntegrationMode.HYBRID) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            botSchedulerStarter.run();
            List<String> failedExts = reloadExtensionsIfActive();
            reloadOrStartDiscord(candidate, activeWebhook, true, callback, null, failedExts);
            return;
        }

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.HYBRID) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            botSchedulerStarter.run();
            List<String> failedExts = reloadExtensionsIfActive();
            reloadOrStartDiscord(candidate, activeWebhook, true, callback,
                    "Switched integration mode from BOT to HYBRID.", failedExts);
            return;
        }

        if (currentMode == IntegrationMode.WEBHOOK && targetMode == IntegrationMode.HYBRID) {
            commitCandidate(candidate);
            WebhookService activeWebhook = ensureWebhookStarted();
            stopDiscord();
            DiscordService targetDiscord = startNewDiscord(activeWebhook);
            botSchedulerStarter.run();
            List<String> failedExts = reloadExtensionsIfActive();
            infoLogger.accept("Switched integration mode from WEBHOOK to HYBRID.");
            asyncRunner.accept(() -> targetDiscord.start(result -> {
                boolean discordOk = result != null && result.successful();
                notifyReload(callback, discordOk && failedExts.isEmpty(),
                        appendDiscordAndExtensionFailures(
                                "Switched integration mode from WEBHOOK to HYBRID.",
                                discordOk, failedExts));
            }));
            return;
        }

        if (currentMode == IntegrationMode.HYBRID && targetMode == IntegrationMode.BOT) {
            stopWebhook();
            commitCandidate(candidate);
            botSchedulerStarter.run();
            List<String> failedExts = reloadExtensionsIfActive();
            reloadOrStartDiscord(candidate, null, true, callback,
                    "Switched integration mode from HYBRID to BOT.", failedExts);
            return;
        }

        if (currentMode == IntegrationMode.HYBRID && targetMode == IntegrationMode.WEBHOOK) {
            switchToWebhook(candidate, "Switched integration mode from HYBRID to WEBHOOK.", false, callback);
            return;
        }

        if (currentMode == IntegrationMode.BOT && targetMode == IntegrationMode.WEBHOOK) {
            switchToWebhook(candidate, "Switched integration mode from BOT to WEBHOOK.", true, callback);
            return;
        }

        if (currentMode == IntegrationMode.WEBHOOK && targetMode == IntegrationMode.BOT) {
            stopWebhook();
            stopDiscord();
            commitCandidate(candidate);
            DiscordService targetDiscord = startNewDiscord(null);
            botSchedulerStarter.run();
            List<String> failedExts = reloadExtensionsIfActive();
            infoLogger.accept("Switched integration mode from WEBHOOK to BOT.");
            asyncRunner.accept(() -> targetDiscord.start(result -> {
                boolean discordOk = result != null && result.successful();
                String base = result != null && result.message() != null
                        ? result.message()
                        : "Switched integration mode from WEBHOOK to BOT.";
                notifyReload(callback, discordOk && failedExts.isEmpty(),
                        appendDiscordAndExtensionFailures(base, discordOk, failedExts));
            }));
        }
    }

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
        if (commandSubsystem != null) {
            commandSubsystem.clearActiveJda();
        }
    }

    private DiscordService startNewDiscord(WebhookService activeWebhook) {
        discordService = createDiscordService();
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
        List<String> failedExts = reloadExtensionsIfActive();
        infoLogger.accept(switchMessage);
        notifyReload(callback, failedExts.isEmpty(),
                appendExtensionFailures(switchMessage, failedExts));
    }

    private List<String> reloadExtensionsIfActive() {
        if (!stopping.get() && commandSubsystem != null) {
            List<String> failed = commandSubsystem.reloadExtensionsWithFailures();
            if (!failed.isEmpty()) {
                warningLogger.accept("Extension reload failed for: " + String.join(", ", failed));
            }
            return failed;
        }
        return List.of();
    }

    private static String appendExtensionFailures(String baseMessage, List<String> failedExts) {
        if (failedExts == null || failedExts.isEmpty()) {
            return baseMessage;
        }
        return baseMessage + " Extension reload failed for: " + String.join(", ", failedExts) + ".";
    }

    private static String appendDiscordAndExtensionFailures(
            String baseMessage, boolean discordOk, List<String> failedExts) {
        if (failedExts == null || failedExts.isEmpty()) {
            return baseMessage;
        }
        if (discordOk) {
            return baseMessage + " (Discord reload succeeded.) Extension reload failed for: "
                    + String.join(", ", failedExts) + ".";
        }
        return baseMessage + " Extension reload failed for: " + String.join(", ", failedExts) + ".";
    }

    private void reloadOrStartDiscord(
            ConfigManager.Candidate candidate,
            WebhookService activeWebhook,
            boolean updateListenersOnReload,
            Consumer<ReloadResult> callback,
            String transitionMessage,
            List<String> failedExts) {
        if (discordService != null && !discordService.isStopping()) {
            final DiscordService targetDiscord = discordService;
            long requestId = targetDiscord.beginReloadRequest();
            asyncRunner.accept(() -> targetDiscord.reload(requestId, candidate, result -> {
                if (updateListenersOnReload) {
                    updateListeners(discordService, webhookService);
                }
                deliverDiscordReloadOutcome(callback, result, transitionMessage, failedExts);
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
        asyncRunner.accept(() -> targetDiscord.start(result ->
                deliverDiscordReloadOutcome(callback, result, transitionMessage, failedExts)));
    }

    private void deliverDiscordReloadOutcome(
            Consumer<ReloadResult> callback,
            ReloadResult result,
            String transitionMessage,
            List<String> failedExts) {
        boolean discordOk = result != null && result.successful();
        boolean hasExtFailures = failedExts != null && !failedExts.isEmpty();
        if (transitionMessage != null) {
            infoLogger.accept(transitionMessage);
            notifyReload(callback, discordOk && !hasExtFailures,
                    appendDiscordAndExtensionFailures(transitionMessage, discordOk, failedExts));
        } else if (hasExtFailures) {
            String base = result != null && result.message() != null
                    ? result.message()
                    : (discordOk ? "Discord reloaded." : "Discord reload failed.");
            notifyReload(callback, false,
                    appendDiscordAndExtensionFailures(base, discordOk, failedExts));
        } else if (callback != null) {
            callback.accept(result);
        }
    }

    private static void notifyReload(
            Consumer<ReloadResult> callback, boolean successful, String message) {
        if (callback != null) {
            callback.accept(new ReloadResult(successful, message));
        }
    }

    public synchronized void shutdown() {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }

        if (eventNotifier != null) {
            eventNotifier.sendServerStop();
        }

        botSchedulerCanceler.run();

        if (commandSubsystem != null) {
            commandSubsystem.shutdown(this::stopDiscord);
        } else {
            stopDiscord();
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
            if (chatListener.getSkinAvatarService() != null) {
                chatListener.getSkinAvatarService().clear();
            }
        }

        infoLogger.accept("MineBridge integration stopped.");
    }

    public MineBridgeStatus getStatus() {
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
                        luckPermsAvailable);
            }
            return new MineBridgeStatus(
                    IntegrationMode.WEBHOOK,
                    "NOT_STARTED",
                    false,
                    0,
                    100,
                    uptime,
                    chatEnabled,
                    eventsEnabled,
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
                    chatEnabled,
                    eventsEnabled,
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
        return chatMetadataService != null ? chatMetadataService.getLuckPermsHook() : null;
    }

    public ChatMetadataService getChatMetadataService() {
        return chatMetadataService;
    }

    public boolean isStopping() {
        return stopping.get();
    }
}
