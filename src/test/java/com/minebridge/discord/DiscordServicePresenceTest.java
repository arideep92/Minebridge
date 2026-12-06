package com.minebridge.discord;

import com.minebridge.config.ConfigManager;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.entities.Activity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DiscordServicePresenceTest {

    @Test
    void resolvesServerAndPlayerCountPlaceholders() {
        assertEquals(
                "12/40 players on Survival SMP",
                DiscordService.resolvePresenceText(
                        "%online%/%max% players on %server%",
                        "Survival SMP",
                        12,
                        40));
    }

    @Test
    void mapsConfiguredDndAndWatchingActivity() {
        ConfigManager.BotPresenceSettings presence =
                new ConfigManager.BotPresenceSettings(
                        "dnd", "watching", "%online% players", "");

        assertEquals(OnlineStatus.DO_NOT_DISTURB, DiscordService.toOnlineStatus(presence.status()));
        Activity activity = DiscordService.createActivity(presence, "SMP", 7, 40);
        assertEquals(Activity.ActivityType.WATCHING, activity.getType());
        assertEquals("7 players", activity.getName());
    }

    @Test
    void noneActivityClearsConfiguredActivity() {
        ConfigManager.BotPresenceSettings presence =
                new ConfigManager.BotPresenceSettings("online", "none", "", "");

        assertNull(DiscordService.createActivity(presence, "SMP", 0, 0));
    }

    @Test
    void blankExpandedActivityTextSafelyReturnsNull() {
        ConfigManager.BotPresenceSettings presence =
                new ConfigManager.BotPresenceSettings("online", "playing", "%server%", "");

        assertNull(DiscordService.createActivity(presence, "", 0, 0));
    }
}
