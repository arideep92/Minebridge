package com.minebridge;

import com.minebridge.command.MineBridgeCommand;
import com.minebridge.command.MineBridgeStatus;
import com.minebridge.achievement.AdvancementAnnouncementManager;
import com.minebridge.achievement.AdvancementListener;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.config.ConfigManager;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.death.DeathListener;
import com.minebridge.death.DeathMessageManager;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.ChatMetadataService;
import com.minebridge.hook.LuckPermsHook;
import com.minebridge.lifecycle.LifecycleManager;
import com.minebridge.logging.MineBridgeSlf4jProvider;
import com.minebridge.listener.ChatListener;
import com.minebridge.listener.PaperChatBridge;
import com.minebridge.listener.PlayerEventListener;
import com.minebridge.branding.StartupBanner;
import com.minebridge.update.UpdateChecker;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class MineBridgePlugin extends JavaPlugin {

    private final long enabledAtNanos = System.nanoTime();
    private ConfigManager configManager;
    private ChatMetadataService chatMetadataService;
    private LuckPermsHook luckPermsHook;
    private LifecycleManager lifecycleManager;
    private CommandSubsystem commandSubsystem;
    private UpdateChecker updateChecker;
    private BukkitTask outgoingTask;

    @Override
    public void onLoad() {
        MineBridgeSlf4jProvider.setDelegateLogger(getLogger());
        ensureCommandSubsystemInitialized();
        if (getServer() != null && getServer().getServicesManager() != null) {
            getServer().getServicesManager().register(
                    MineBridgeBootstrap.class,
                    commandSubsystem.getBootstrap(),
                    this,
                    ServicePriority.Normal);
        }
    }

    private CommandSubsystem ensureCommandSubsystemInitialized() {
        if (commandSubsystem == null) {
            commandSubsystem = new CommandSubsystem(
                    getDescription().getVersion(),
                    () -> {
                        ConfigManager.Settings s = configManager != null ? configManager.currentSettings() : null;
                        com.minebridge.discord.IntegrationMode mode = s != null && s.mode() != null
                                ? s.mode()
                                : (configManager != null ? configManager.mode() : com.minebridge.discord.IntegrationMode.BOT);
                        return com.minebridge.api.IntegrationMode.valueOf(mode.name());
                    },
                    getDataFolder().toPath().resolve("extensions"),
                    getLogger(),
                    msg -> getLogger().info(msg),
                    msg -> getLogger().warning(msg),
                    msg -> getLogger().severe(msg));
        }
        return commandSubsystem;
    }

    @Override
    public void onEnable() {
        MineBridgeSlf4jProvider.setDelegateLogger(getLogger());
        saveDefaultConfig();

        configManager = new ConfigManager(this);
        ConfigManager.Candidate initialCandidate = null;
        try {
            initialCandidate = configManager.loadCandidate();
            if (initialCandidate != null && initialCandidate.valid() && initialCandidate.settings() != null) {
                configManager.commit(initialCandidate);
            }
        } catch (Throwable t) {
            getLogger().warning("Could not pre-load configuration: " + t.getMessage());
        }

        chatMetadataService = new ChatMetadataService(configManager, msg -> getLogger().warning(msg));
        luckPermsHook = chatMetadataService.getLuckPermsHook();

        boolean bannerEnabled = (initialCandidate != null && initialCandidate.settings() != null && initialCandidate.settings().startup() != null)
                ? initialCandidate.settings().startup().banner()
                : configManager.startupBannerEnabled();

        String bannerMode = (initialCandidate != null && initialCandidate.settings() != null && initialCandidate.settings().mode() != null)
                ? initialCandidate.settings().mode().name()
                : configManager.mode().name();

        if (bannerEnabled) {
            StartupBanner.display(
                    getServer(),
                    msg -> getLogger().info(msg),
                    getDescription().getVersion(),
                    bannerMode,
                    true);
        }

        final AtomicReference<ConfigManager.Candidate> initialCandidateRef =
                new AtomicReference<>(initialCandidate);
        lifecycleManager = new LifecycleManager(
                this,
                configManager,
                () -> {
                    ConfigManager.Candidate preloaded = initialCandidateRef.getAndSet(null);
                    return preloaded != null ? preloaded : configManager.loadCandidate();
                },
                chatMetadataService,
                cfg -> new DiscordService(this, cfg),
                cfg -> createWebhookService(cfg, getLogger()),
                task -> {
                    try {
                        getServer().getScheduler().runTaskAsynchronously(this, task);
                    } catch (IllegalPluginAccessException ignored) {
                        // Plugin is disabling or disabled during shutdown; async startup is skipped safely.
                    }
                },
                () -> {
                    if (outgoingTask != null) {
                        outgoingTask.cancel();
                    }
                    try {
                        outgoingTask = getServer().getScheduler().runTaskTimerAsynchronously(
                                this, () -> {
                                    DiscordService svc = lifecycleManager != null
                                            ? lifecycleManager.getDiscordService() : null;
                                    if (svc != null) {
                                        svc.processOutgoing();
                                    }
                                }, 20L, 5L);
                    } catch (IllegalPluginAccessException ignored) {
                        // Plugin is disabling or disabled during shutdown; timer scheduling is skipped safely.
                    }
                },
                () -> {
                    if (outgoingTask != null) {
                        outgoingTask.cancel();
                        outgoingTask = null;
                    }
                },
                msg -> getLogger().info(msg),
                msg -> getLogger().warning(msg),
                this::getUptimeMillis
        );

        ensureCommandSubsystemInitialized();
        if (getServer() != null && getServer().getServicesManager() != null) {
            getServer().getServicesManager().register(
                    MineBridgeAPI.class,
                    commandSubsystem.getApi(),
                    this,
                    ServicePriority.Normal);
        }
        lifecycleManager.setCommandSubsystem(commandSubsystem);
        lifecycleManager.start();
        scheduleDeferredExtensionActivation(commandSubsystem);

        ChatListener chatListener = lifecycleManager.getChatListener();
        DiscordEventNotifier eventNotifier = lifecycleManager.getEventNotifier();

        boolean updateCheckerEnabled = configManager.currentSettings() != null
                && configManager.currentSettings().updateCheckerEnabled();
        updateChecker = new UpdateChecker(
                getDescription().getVersion(),
                updateCheckerEnabled,
                msg -> getLogger().info(msg),
                msg -> getLogger().warning(msg)
        );

        if (updateCheckerEnabled) {
            updateChecker.checkForUpdateAsync().thenAccept(result -> {
                if (!isEnabled() || result == null) {
                    return;
                }
                updateChecker.notifyConsole(result, msg -> {
                    if (getServer() != null) {
                        try {
                            var console = getServer().getConsoleSender();
                            if (console != null) {
                                console.sendMessage(msg);
                                return;
                            }
                        } catch (Throwable ignored) {}
                    }
                    getLogger().info(msg);
                }, msg -> {
                    if (getServer() != null) {
                        try {
                            var console = getServer().getConsoleSender();
                            if (console != null) {
                                console.sendMessage(msg);
                                return;
                            }
                        } catch (Throwable ignored) {}
                    }
                    getLogger().warning(msg);
                });
                if (result.updateAvailable() && configManager.adminUpdateNotificationEnabled()) {
                    try {
                        getServer().getScheduler().runTask(this, () -> {
                            if (isEnabled()) {
                                updateChecker.notifyAdmins(result, getServer().getOnlinePlayers());
                            }
                        });
                    } catch (IllegalPluginAccessException ignored) {
                        // The server is shutting down; no online notification is needed.
                    } catch (NoSuchMethodError error) {
                        getLogger().warning(
                                "Could not schedule the update notification because the server scheduler API is unavailable.");
                    }
                }
            });
        }

        getServer().getPluginManager().registerEvents(chatListener, this);
        PaperChatBridge.registerIfAvailable(this, chatListener);
        getServer().getPluginManager().registerEvents(
                new PlayerEventListener(eventNotifier, configManager, updateChecker, chatMetadataService), this);
        getServer().getPluginManager().registerEvents(
                new DeathListener(new DeathMessageManager(this, configManager, eventNotifier)),
                this);
        getServer().getPluginManager().registerEvents(
                new AdvancementListener(new AdvancementAnnouncementManager(
                        this, configManager, eventNotifier)),
                this);

        PluginCommand command = getCommand("minebridge");
        if (command != null) {
            MineBridgeCommand handler = new MineBridgeCommand(this);
            command.setExecutor(handler);
            command.setTabCompleter(handler);
        } else {
            getLogger().severe("Command 'minebridge' is missing from plugin.yml!");
        }

        getLogger().info("MineBridge enabled.");
    }

    @Override
    public void onDisable() {
        if (outgoingTask != null) {
            outgoingTask.cancel();
            outgoingTask = null;
        }
        if (updateChecker != null) {
            updateChecker.shutdown();
            updateChecker = null;
        }
        if (lifecycleManager != null) {
            lifecycleManager.shutdown();
            lifecycleManager = null;
        }
        if (commandSubsystem != null && getServer() != null && getServer().getServicesManager() != null) {
            getServer().getServicesManager().unregister(MineBridgeAPI.class, commandSubsystem.getApi());
            getServer().getServicesManager().unregister(MineBridgeBootstrap.class, commandSubsystem.getBootstrap());
        }
        commandSubsystem = null;
        StartupBanner.reset();
        MineBridgeSlf4jProvider.clearDelegateLogger(getLogger());
    }

    public CommandSubsystem getCommandSubsystem() {
        return commandSubsystem;
    }

    /**
     * Defers initial extension activation until Paper/Bukkit completes the plugin
     * enable sequence (tick 1 on the primary thread). Falls back to synchronous
     * activation only when no scheduler is available (e.g. headless unit tests).
     */
    void scheduleDeferredExtensionActivation(CommandSubsystem subsystem) {
        if (subsystem == null) {
            return;
        }
        if (getServer() == null || getServer().getScheduler() == null) {
            subsystem.enableExtensions();
            return;
        }
        try {
            getServer().getScheduler().runTask(this, () -> {
                if (isEnabled() && commandSubsystem == subsystem) {
                    subsystem.enableExtensions();
                }
            });
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled before deferred activation could be scheduled.
        }
    }

    public java.util.concurrent.Executor getMainThreadExecutor() {
        return task -> {
            if (getServer() != null && getServer().getScheduler() != null) {
                getServer().getScheduler().runTask(this, task);
            } else {
                task.run();
            }
        };
    }

    public void reloadMineBridge(Consumer<ReloadResult> callback) {
        if (lifecycleManager != null) {
            lifecycleManager.reload(result -> {
                if (result != null && result.successful() && configManager != null && updateChecker != null) {
                    ConfigManager.Settings current = configManager.currentSettings();
                    if (current != null) {
                        updateChecker.setEnabled(current.updateCheckerEnabled());
                    }
                }
                deliverReloadResult(callback, result);
            });
        } else if (callback != null) {
            deliverReloadResult(callback, new ReloadResult(false, "LifecycleManager is not initialized."));
        }
    }

    private void deliverReloadResult(
            Consumer<ReloadResult> callback, ReloadResult result) {
        if (!isEnabled() || callback == null) {
            return;
        }
        if (getServer() == null || getServer().getScheduler() == null) {
            callback.accept(result);
            return;
        }
        try {
            getServer().getScheduler().runTask(this, () -> {
                if (isEnabled()) {
                    callback.accept(result);
                }
            });
        } catch (IllegalPluginAccessException exception) {
            if (isEnabled()) {
                getLogger().warning(
                        "Could not deliver the Discord reload result because the server scheduler is unavailable.");
            }
        }
    }

    public MineBridgeStatus getStatus() {
        return lifecycleManager != null ? lifecycleManager.getStatus() : null;
    }

    public long getUptimeMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - enabledAtNanos);
    }

    public DiscordService getDiscordService() {
        return lifecycleManager != null ? lifecycleManager.getDiscordService() : null;
    }

    public WebhookService getWebhookService() {
        return lifecycleManager != null ? lifecycleManager.getWebhookService() : null;
    }

    public ConfigManager getConfigManager() {
        return configManager;
    }

    public LifecycleManager getLifecycleManager() {
        return lifecycleManager;
    }

    public LuckPermsHook getLuckPermsHook() {
        return chatMetadataService != null ? chatMetadataService.getLuckPermsHook() : luckPermsHook;
    }

    public ChatMetadataService getChatMetadataService() {
        return chatMetadataService;
    }

    static WebhookService createWebhookService(
            ConfigManager config, java.util.logging.Logger logger) {
        return createWebhookService(config, null, logger);
    }

    static WebhookService createWebhookService(
            ConfigManager config,
            okhttp3.Call.Factory callFactory,
            java.util.logging.Logger logger) {
        Consumer<String> info = logger != null ? logger::info : null;
        Consumer<String> warn = logger != null ? logger::warning : null;
        return new WebhookService(config, callFactory, info, warn, null);
    }

    public UpdateChecker getUpdateChecker() {
        return updateChecker;
    }
}
