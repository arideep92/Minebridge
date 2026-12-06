package com.minebridge.listener;

import com.minebridge.discord.DiscordEmbedFactory;
import com.minebridge.discord.DiscordEventDeduplicator;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordEventsPolicy;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.RelayMessageFormatter;
import com.minebridge.discord.WebhookService;
import com.minebridge.config.ConfigManager;
<<<<<<< HEAD
=======
import com.minebridge.hook.ChatMetadataService;
>>>>>>> origin/main
import com.minebridge.update.UpdateChecker;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
public final class PlayerEventListener implements Listener {

    private final DiscordEventNotifier notifier;
    private final ConfigManager config;
    private final UpdateChecker updateChecker;
<<<<<<< HEAD
    private final DiscordEventDeduplicator deduplicator = new DiscordEventDeduplicator();

    public PlayerEventListener(DiscordService discord, ConfigManager config) {
        this(new DiscordEventNotifier(discord, config), config, null);
    }

    public PlayerEventListener(WebhookService webhook, ConfigManager config) {
        this(new DiscordEventNotifier(webhook, config), config, null);
=======
    private final ChatMetadataService chatMetadata;
    private final DiscordEventDeduplicator deduplicator = new DiscordEventDeduplicator();

    public PlayerEventListener(DiscordService discord, ConfigManager config) {
        this(new DiscordEventNotifier(discord, config), config, null, null);
    }

    public PlayerEventListener(WebhookService webhook, ConfigManager config) {
        this(new DiscordEventNotifier(webhook, config), config, null, null);
>>>>>>> origin/main
    }

    public PlayerEventListener(
            DiscordService discord, WebhookService webhook, ConfigManager config) {
<<<<<<< HEAD
        this(new DiscordEventNotifier(discord, webhook, config), config, null);
    }

    public PlayerEventListener(DiscordEventNotifier notifier, ConfigManager config) {
        this(notifier, config, null);
=======
        this(new DiscordEventNotifier(discord, webhook, config), config, null, null);
    }

    public PlayerEventListener(DiscordEventNotifier notifier, ConfigManager config) {
        this(notifier, config, null, null);
>>>>>>> origin/main
    }

    public PlayerEventListener(
            DiscordEventNotifier notifier, ConfigManager config, UpdateChecker updateChecker) {
<<<<<<< HEAD
        this.notifier = notifier;
        this.config = config;
        this.updateChecker = updateChecker;
=======
        this(notifier, config, updateChecker, null);
    }

    public PlayerEventListener(
            DiscordEventNotifier notifier,
            ConfigManager config,
            UpdateChecker updateChecker,
            ChatMetadataService chatMetadata) {
        this.notifier = notifier;
        this.config = config;
        this.updateChecker = updateChecker;
        this.chatMetadata = chatMetadata;
>>>>>>> origin/main
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        var player = event.getPlayer();
        if (updateChecker != null && updateChecker.hasCachedUpdate()) {
<<<<<<< HEAD
            updateChecker.notifyIfAdmin(player, updateChecker.getCachedResult());
        }

        ConfigManager.Settings current = config.currentSettings();
=======
            if (config == null || (config.adminUpdateNotificationEnabled() && config.adminUpdateNotificationOnJoinEnabled())) {
                updateChecker.notifyIfAdmin(player, updateChecker.getCachedResult());
            }
        }

        if (config == null || notifier == null) {
            return;
        }
        ConfigManager.Settings current = config.currentSettings();
        if (current == null) {
            return;
        }
>>>>>>> origin/main
        ConfigManager.DiscordEventsSettings settings = current.discordEvents();
        boolean firstJoin = PlayerEventClassifier.isFirstJoin(player.hasPlayedBefore());
        if (!current.eventsEnabled()
                || !DiscordEventsPolicy.playerEventEnabled(settings, true, firstJoin)
                || deduplicator.alreadySent(player.getUniqueId(), "join")) {
            return;
        }
        boolean welcome = firstJoin && settings.firstJoinEnabled();
        String template = welcome
                ? config.message(
                        "messages.player-first-join",
                        "🌟 Welcome **{player}** to the server for the first time!")
                : config.message(
                        "messages.player-join",
                        "🟢 **{player}** joined the server.");
<<<<<<< HEAD
        String description = RelayMessageFormatter.formatForDiscord(
                template,
                player.getName(),
                "",
                java.time.Instant.now().toString(),
                current.serverName(),
                "");
        var embed = DiscordEmbedFactory.playerJoined(
                player.getName(), description, welcome, notifier.footer(), notifier.footerIconUrl());
=======
        String description = formatPlayerMessage(player, template, current.serverName());
>>>>>>> origin/main
        String channelId = settings.playerEventsChannelId().isBlank()
                ? current.channelId() : settings.playerEventsChannelId();
        if (DiscordEventsPolicy.playerEmbedEnabled(settings)) {
            var embed = DiscordEmbedFactory.playerJoined(
                    player.getName(), description, welcome, notifier.footer(), notifier.footerIconUrl());
            notifier.send(channelId, embed, player.getUniqueId());
        } else {
            notifier.sendText(channelId, player.getName(), player.getUniqueId(), description);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (config == null || notifier == null) {
            return;
        }
        ConfigManager.Settings current = config.currentSettings();
        if (current == null) {
            return;
        }
        ConfigManager.DiscordEventsSettings settings = current.discordEvents();
        var player = event.getPlayer();
        if (!current.eventsEnabled()
                || !DiscordEventsPolicy.playerEventEnabled(settings, false, false)
                || deduplicator.alreadySent(player.getUniqueId(), "leave")) {
            return;
        }
        String description = formatPlayerMessage(
                player,
                config.message(
                        "messages.player-leave",
                        "🔴 **{player}** left the server."),
                current.serverName());
        String channelId = settings.playerEventsChannelId().isBlank()
                ? current.channelId() : settings.playerEventsChannelId();
        if (DiscordEventsPolicy.playerEmbedEnabled(settings)) {
            notifier.send(
                    channelId,
                    DiscordEmbedFactory.playerLeft(
                            player.getName(), description, notifier.footer(), notifier.footerIconUrl()),
                    player.getUniqueId());
        } else {
            notifier.sendText(channelId, player.getName(), player.getUniqueId(), description);
        }
    }

    private String formatPlayerMessage(
            org.bukkit.entity.Player player, String template, String serverName) {
        String preparedTemplate = chatMetadata != null
                ? chatMetadata.applyPlaceholders(player, template)
                : template;
        String nickname = chatMetadata != null ? chatMetadata.getNickname(player) : "";
        String prefix = chatMetadata != null ? chatMetadata.getPrefix(player) : "";
        String suffix = chatMetadata != null ? chatMetadata.getSuffix(player) : "";
        String world = chatMetadata != null ? chatMetadata.getWorldName(player) : "";
        String worldAlias = chatMetadata != null ? chatMetadata.getWorldAlias(player) : "";
        return RelayMessageFormatter.formatForDiscord(
                preparedTemplate,
                player.getName(),
                nickname,
                "",
                java.time.Instant.now().toString(),
<<<<<<< HEAD
                current.serverName(),
                "");
        notifier.send(
                settings.playerEventsChannelId().isBlank()
                        ? current.channelId() : settings.playerEventsChannelId(),
                DiscordEmbedFactory.playerLeft(
                        player.getName(), description, notifier.footer(), notifier.footerIconUrl()));
=======
                serverName,
                prefix,
                suffix,
                world,
                worldAlias);
>>>>>>> origin/main
    }
}
