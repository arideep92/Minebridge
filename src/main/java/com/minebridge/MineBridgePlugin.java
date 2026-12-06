package com.minebridge;

import com.minebridge.command.MineBridgeCommand;
import com.minebridge.command.MineBridgeStatus;
import com.minebridge.achievement.AdvancementAnnouncementManager;
import com.minebridge.achievement.AdvancementListener;
import com.minebridge.config.ConfigManager;
import com.minebridge.death.DeathListener;
import com.minebridge.death.DeathMessageManager;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
<<<<<<< HEAD
=======
import com.minebridge.hook.ChatMetadataService;
>>>>>>> origin/main
import com.minebridge.hook.LuckPermsHook;
import com.minebridge.lifecycle.LifecycleManager;
import com.minebridge.listener.ChatListener;
import com.minebridge.listener.PaperChatBridge;
import com.minebridge.listener.PlayerEventListener;
<<<<<<< HEAD
=======
import com.minebridge.branding.StartupBanner;
>>>>>>> origin/main
import com.minebridge.update.UpdateChecker;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class MineBridgePlugin extends JavaPlugin {

    private final long enabledAtNanos = System.nanoTime();
    private ConfigManager configManager;
<<<<<<< HEAD
=======
    private ChatMetadataService chatMetadataService;
>>>>>>> origin/main
    private LuckPermsHook luckPermsHook;
    private LifecycleManager lifecycleManager;
    private UpdateChecker updateChecker;
    private BukkitTask outgoingTask;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        configManager = new ConfigManager(this);
<<<<<<< HEAD
        luckPermsHook = new LuckPermsHook();

        lifecycleManager = new LifecycleManager(
                this,
                configManager,
                luckPermsHook,
                cfg -> new DiscordService(this, cfg),
                cfg -> new WebhookService(cfg),
                task -> {
                    try {
                        getServer().getScheduler().runTaskAsynchronously(this, task);
                    } catch (IllegalPluginAccessException ignored) {}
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
                    } catch (IllegalPluginAccessException ignored) {}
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

        lifecycleManager.start();

        ChatListener chatListener = lifecycleManager.getChatListener();
        DiscordEventNotifier eventNotifier = lifecycleManager.getEventNotifier();

        boolean updateCheckerEnabled = configManager.currentSettings().updateCheckerEnabled();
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
                updateChecker.notifyConsole(result, msg -> getLogger().info(msg), msg -> getLogger().warning(msg));
                if (result.updateAvailable()) {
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
        getServer().getPluginManager().registerEvents(
                new PlayerEventListener(eventNotifier, configManager, updateChecker), this);
=======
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
                    } catch (IllegalPluginAccessException ignored) {}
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
                    } catch (IllegalPluginAccessException ignored) {}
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

        lifecycleManager.start();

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
                        // Plugin is disabled or server is shutting down; do not touch Bukkit online players off-thread
                    } catch (NoSuchMethodError ignored) {
                        // Fallback for test environments without Bukkit scheduler implementation
                        updateChecker.notifyAdmins(result, getServer().getOnlinePlayers());
                    }
                }
            });
        }

        getServer().getPluginManager().registerEvents(chatListener, this);
        PaperChatBridge.registerIfAvailable(this, chatListener);
        getServer().getPluginManager().registerEvents(
                new PlayerEventListener(eventNotifier, configManager, updateChecker, chatMetadataService), this);
>>>>>>> origin/main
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
<<<<<<< HEAD
        if (updateChecker != null) {
            updateChecker.shutdown();
        }
        if (lifecycleManager != null) {
            lifecycleManager.shutdown();
=======
        if (outgoingTask != null) {
            outgoingTask.cancel();
            outgoingTask = null;
>>>>>>> origin/main
        }
        if (updateChecker != null) {
            updateChecker.shutdown();
            updateChecker = null;
        }
        if (lifecycleManager != null) {
            lifecycleManager.shutdown();
            lifecycleManager = null;
        }
        StartupBanner.reset();
    }

    public void reloadMineBridge(Consumer<ReloadResult> callback) {
        if (lifecycleManager != null) {
<<<<<<< HEAD
            lifecycleManager.reload(result -> deliverReloadResult(callback, result));
=======
            lifecycleManager.reload(result -> {
                if (result != null && result.successful() && configManager != null && updateChecker != null) {
                    ConfigManager.Settings current = configManager.currentSettings();
                    if (current != null) {
                        updateChecker.setEnabled(current.updateCheckerEnabled());
                    }
                }
                deliverReloadResult(callback, result);
            });
>>>>>>> origin/main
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
<<<<<<< HEAD
        return luckPermsHook;
=======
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
>>>>>>> origin/main
    }

    public UpdateChecker getUpdateChecker() {
        return updateChecker;
    }
}
