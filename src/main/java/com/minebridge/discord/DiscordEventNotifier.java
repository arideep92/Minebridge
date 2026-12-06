package com.minebridge.discord;

import com.minebridge.config.ConfigManager;
import net.dv8tion.jda.api.entities.MessageEmbed;

import java.util.UUID;

public final class DiscordEventNotifier {

    private volatile DiscordService discord;
    private volatile WebhookService webhook;
    private final ConfigManager config;

    public DiscordEventNotifier(DiscordService discord, ConfigManager config) {
        this(discord, null, config);
    }

    public DiscordEventNotifier(WebhookService webhook, ConfigManager config) {
        this(null, webhook, config);
    }

    public DiscordEventNotifier(
            DiscordService discord,
            WebhookService webhook,
            ConfigManager config) {
        this.discord = discord;
        this.webhook = webhook;
        this.config = config;
    }

    public void updateServices(DiscordService discord, WebhookService webhook) {
        this.discord = discord;
        this.webhook = webhook;
    }

    public void send(String channelId, MessageEmbed embed) {
<<<<<<< HEAD
=======
        send(channelId, embed, (UUID) null);
    }

    public void send(String channelId, MessageEmbed embed, UUID playerUuid) {
>>>>>>> origin/main
        ConfigManager.Settings current = config.currentSettings();
        ConfigManager.DiscordEventsSettings settings = current.discordEvents();
        if (!settings.enabled() || !settings.embedsEnabled() || embed == null) {
            return;
        }

        if (current.mode() == IntegrationMode.WEBHOOK) {
            if (webhook != null) {
<<<<<<< HEAD
                webhook.sendEmbed(embed);
=======
                if (playerUuid != null) {
                    webhook.sendPlayerEmbed(embed, playerUuid);
                } else {
                    webhook.sendEmbed(embed);
                }
            }
        } else if (current.mode() == IntegrationMode.HYBRID) {
            if (current.hybrid().eventDelivery() == IntegrationMode.BOT) {
                if (discord != null) {
                    discord.sendEventEmbed(channelId, embed);
                }
            } else {
                if (webhook != null) {
                    if (playerUuid != null) {
                        webhook.sendPlayerEmbed(embed, playerUuid);
                    } else {
                        webhook.sendEmbed(embed);
                    }
                }
>>>>>>> origin/main
            }
        } else {
            if (discord != null) {
                discord.sendEventEmbed(channelId, embed);
            }
        }
<<<<<<< HEAD
    }

    public String footer() {
        ConfigManager.Settings current = config.currentSettings();
        String text = current.embedFooter() != null && !current.embedFooter().text().isBlank()
                ? current.embedFooter().text()
                : current.discordEvents().footer();
        if (text == null || text.isBlank()) {
            text = DiscordEmbedFactory.DEFAULT_FOOTER;
=======
    }

    public void sendText(String channelId, String playerName, UUID playerUuid, String message) {
        ConfigManager.Settings current = config != null ? config.currentSettings() : null;
        if (current == null || message == null || message.isBlank()) {
            return;
        }
        ConfigManager.DiscordEventsSettings settings = current.discordEvents();
        if (!settings.enabled()) {
            return;
        }
        boolean deliverViaWebhook = current.mode() == IntegrationMode.WEBHOOK
                || (current.mode() == IntegrationMode.HYBRID
                        && current.hybrid().eventDelivery() == IntegrationMode.WEBHOOK);
        if (deliverViaWebhook) {
            if (webhook != null) {
                if (playerUuid != null) {
                    String usernameTemplate = current.webhook() != null
                            ? current.webhook().username() : "{prefix}{player}";
                    String username = (playerName != null && !playerName.isBlank())
                            ? RelayMessageFormatter.formatWebhookUsername(
                                    usernameTemplate, playerName, serverName(), "")
                            : serverName();
                    webhook.sendPlayer(playerUuid, username, message);
                } else {
                    webhook.send(message);
                }
            }
        } else if (discord != null) {
            discord.sendPlainMessage(channelId, message);
        }
    }

    public void sendServerStart() {
        ConfigManager.Settings current = config != null ? config.currentSettings() : null;
        if (current == null) {
            return;
        }
        ConfigManager.DiscordEventsSettings settings = current.discordEvents();
        if (!DiscordEventsPolicy.serverEventEnabled(settings, true)) {
            return;
        }
        String channelId = settings.serverEventsChannelId().isBlank()
                ? current.channelId() : settings.serverEventsChannelId();
        send(channelId, DiscordEmbedFactory.serverStarted(serverName(), footerIconUrl()));
    }

    public void sendServerStop() {
        ConfigManager.Settings current = config != null ? config.currentSettings() : null;
        if (current == null) {
            return;
        }
        ConfigManager.DiscordEventsSettings settings = current.discordEvents();
        if (!DiscordEventsPolicy.serverEventEnabled(settings, false)) {
            return;
        }
        String channelId = settings.serverEventsChannelId().isBlank()
                ? current.channelId() : settings.serverEventsChannelId();
        MessageEmbed embed = DiscordEmbedFactory.serverStopped(serverName(), footerIconUrl());
        boolean deliverViaWebhook = current.mode() == IntegrationMode.WEBHOOK
                || (current.mode() == IntegrationMode.HYBRID
                        && current.hybrid().eventDelivery() == IntegrationMode.WEBHOOK);
        if (deliverViaWebhook) {
            send(channelId, embed);
        } else if (settings.enabled() && settings.embedsEnabled() && discord != null) {
            discord.sendEventEmbedSync(
                    channelId, embed, DiscordService.DEFAULT_SHUTDOWN_EMBED_TIMEOUT_MS);
        }
    }

    public String footer() {
        ConfigManager.Settings current = config != null ? config.currentSettings() : null;
        if (current == null) {
            return "";
        }
        String text = current.embedFooter() != null && !current.embedFooter().text().isBlank()
                ? current.embedFooter().text()
                : current.discordEvents().footer();
        if (DiscordEmbedFactory.isDefaultFooter(text)) {
            return "";
>>>>>>> origin/main
        }
        String serverName = current.serverName() != null && !current.serverName().isBlank()
                ? current.serverName()
                : "Minecraft Server";
        return text.replace("{server}", serverName);
    }

    public String footerIconUrl() {
<<<<<<< HEAD
        ConfigManager.Settings current = config.currentSettings();
        return current.embedFooter() != null ? current.embedFooter().iconUrl() : "";
=======
        ConfigManager.Settings current = config != null ? config.currentSettings() : null;
        return current != null && current.embedFooter() != null ? current.embedFooter().iconUrl() : "";
    }

    private String serverName() {
        ConfigManager.Settings current = config != null ? config.currentSettings() : null;
        if (current == null || current.serverName() == null || current.serverName().isBlank()) {
            return "Minecraft Server";
        }
        return current.serverName();
>>>>>>> origin/main
    }
}
