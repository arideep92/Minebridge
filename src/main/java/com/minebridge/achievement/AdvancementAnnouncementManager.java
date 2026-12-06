package com.minebridge.achievement;

import com.minebridge.MineBridgePlugin;
import com.minebridge.config.ConfigManager;
import com.minebridge.config.ConfigManager.AchievementSettings;
import com.minebridge.discord.DiscordEmbedFactory;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordEventsPolicy;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.WebhookService;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;

import java.util.function.Consumer;

public final class AdvancementAnnouncementManager {

    private final MineBridgePlugin plugin;
    private final ConfigManager config;
    private final DiscordEventNotifier notifier;
    private final AdvancementAnnouncementDeduplicator deduplicator;
    private final Consumer<String> minecraftBroadcaster;

    public AdvancementAnnouncementManager(
            MineBridgePlugin plugin, ConfigManager config, DiscordService discord) {
        this(plugin, config, new DiscordEventNotifier(discord, config),
                new AdvancementAnnouncementDeduplicator());
    }

    public AdvancementAnnouncementManager(
            MineBridgePlugin plugin, ConfigManager config, WebhookService webhook) {
        this(plugin, config, new DiscordEventNotifier(webhook, config),
                new AdvancementAnnouncementDeduplicator());
    }

    public AdvancementAnnouncementManager(
            MineBridgePlugin plugin,
            ConfigManager config,
            DiscordService discord,
            WebhookService webhook) {
        this(plugin, config, new DiscordEventNotifier(discord, webhook, config),
                new AdvancementAnnouncementDeduplicator());
    }

    public AdvancementAnnouncementManager(
            MineBridgePlugin plugin, ConfigManager config, DiscordEventNotifier notifier) {
        this(plugin, config, notifier, new AdvancementAnnouncementDeduplicator());
    }

    AdvancementAnnouncementManager(
            MineBridgePlugin plugin,
            ConfigManager config,
            DiscordEventNotifier notifier,
            AdvancementAnnouncementDeduplicator deduplicator) {
        this(
                plugin,
                config,
                notifier,
                deduplicator,
                message -> {
                    if (plugin != null && plugin.getServer() != null) {
                        plugin.getServer().broadcastMessage(message);
                    }
                });
    }

    AdvancementAnnouncementManager(
            MineBridgePlugin plugin,
            ConfigManager config,
            DiscordEventNotifier notifier,
            AdvancementAnnouncementDeduplicator deduplicator,
            Consumer<String> minecraftBroadcaster) {
        this.plugin = plugin;
        this.config = config;
        this.notifier = notifier;
        this.deduplicator = deduplicator;
        this.minecraftBroadcaster = minecraftBroadcaster;
    }

    public void handleAdvancement(PlayerAdvancementDoneEvent event) {
        ConfigManager.Settings currentSettings = config.currentSettings();
        AchievementSettings settings = currentSettings.achievements();
        if (!currentSettings.advancementsEnabled() || !settings.enabled()) {
            return;
        }

        Advancement advancement = event.getAdvancement();
        AdvancementDisplay display = advancement.getDisplay();
        if (display == null) {
            return;
        }
        Player player = event.getPlayer();
        AdvancementContext context = AdvancementClassifier.createContext(
                player.getName(),
                player.getUniqueId(),
                advancement.getKey().toString(),
                display.getTitle(),
                display.getDescription(),
                display.getType());
        if (!AdvancementAnnouncementPolicy.enabled(settings, context)) {
            return;
        }
        if (deduplicator.alreadyAnnounced(
                player.getUniqueId(), advancement.getKey().toString())) {
            return;
        }

        String template = context.challenge()
                ? settings.challengeMessageTemplate()
                : settings.messageTemplate();
        if (settings.minecraftEnabled() && minecraftBroadcaster != null) {
            suppressNativePaperAdvancementMessage(event);
            minecraftBroadcaster.accept(
                    AdvancementMessageFormatter.formatMinecraft(template, context));
        }
        if (settings.discordEnabled()) {
            ConfigManager.DiscordEventsSettings eventSettings =
                    currentSettings.discordEvents();
            if (DiscordEventsPolicy.achievementEnabled(
                    eventSettings, context.category(), context.challenge())) {
                String title = AdvancementMessageFormatter.formatDiscord(
                        context.challenge()
                                ? settings.challengeEmbedTitle() : settings.embedTitle(),
                        context);
                String description = AdvancementMessageFormatter.formatDiscord(
                        context.challenge()
                                ? settings.challengeEmbedDescription()
                                : settings.embedDescription(),
                        context);
                int defaultCategoryColor = DiscordEmbedFactory.categoryColor(
                        context.category(), context.challenge());
                int configuredColor = settings.embedColor();
                int color = (configuredColor != 0
                        && configuredColor != 0x2196F3
                        && configuredColor != DiscordEmbedFactory.ADVANCEMENT_COLOR)
                        ? configuredColor
                        : defaultCategoryColor;
                var embed = DiscordEmbedFactory.advancement(
                        title,
                        description,
                        context.player(),
                        context.title(),
                        context.category().displayName(),
                        context.challenge(),
                        color,
                        notifier.footer(),
                        notifier.footerIconUrl(),
<<<<<<< HEAD
                        java.time.Instant.now());
=======
                        null);
>>>>>>> origin/main
                String channelId = eventSettings.achievementsChannelId().isBlank()
                        ? settings.discordChannelId().isBlank()
                                ? currentSettings.channelId()
                                : settings.discordChannelId()
                        : eventSettings.achievementsChannelId();
                notifier.send(channelId, embed, player.getUniqueId());
            }
        }
    }

    private static void suppressNativePaperAdvancementMessage(PlayerAdvancementDoneEvent event) {
        try {
            Class<?> componentClass = Class.forName("net.kyori.adventure.text.Component");
            var method = event.getClass().getMethod("message", componentClass);
            method.invoke(event, new Object[] { null });
        } catch (Throwable t) {
            com.minebridge.hook.HookUtil.checkFatal(t);
        }
    }
}
