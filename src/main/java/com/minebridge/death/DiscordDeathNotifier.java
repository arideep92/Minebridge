package com.minebridge.death;

import com.minebridge.config.ConfigManager.DeathSettings;
import com.minebridge.discord.DiscordEmbedFactory;
import com.minebridge.discord.DiscordEventNotifier;

import java.util.UUID;

public final class DiscordDeathNotifier {

    private final DiscordEventNotifier notifier;

    public DiscordDeathNotifier(DiscordEventNotifier notifier) {
        this.notifier = notifier;
    }

    public void notify(
            DeathSettings settings,
            String channelId,
            DeathContext context,
            String message) {
        String titleTemplate = settings.embedTitle() != null ? settings.embedTitle() : "";
        if ("☠ Player death".equalsIgnoreCase(titleTemplate) || "DEATH".equalsIgnoreCase(titleTemplate)
                || "PLAYER DEATH".equalsIgnoreCase(titleTemplate)) {
            titleTemplate = "";
        }
        String title = titleTemplate.isBlank() ? "" : DeathMessageFormatter.formatDiscord(titleTemplate, context, message);
        String descTemplate = settings.embedDescription() != null && !settings.embedDescription().isBlank()
                ? settings.embedDescription()
                : "{message}";
        if ("{message}\nCategory: {category}\nCause: {cause}".equals(descTemplate)) {
            descTemplate = "{message}";
        }
        String description = DeathMessageFormatter.formatDiscord(
                descTemplate, context, message);
        UUID victimUuid = context != null ? context.victimUuid() : null;
        if (!settings.embedEnabled()) {
            String victimName = context != null ? context.victim() : "";
            notifier.sendText(channelId, victimName, victimUuid, description);
            return;
        }
        var embed = DiscordEmbedFactory.death(
                title,
                description,
                context,
                settings.embedColor(),
                notifier.footer(),
                notifier.footerIconUrl());
<<<<<<< HEAD
        notifier.send(channelId, embed);
=======
        notifier.send(channelId, embed, victimUuid);
>>>>>>> origin/main
    }
}
