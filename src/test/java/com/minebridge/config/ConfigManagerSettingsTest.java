package com.minebridge.config;

import org.junit.jupiter.api.Test;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigManagerSettingsTest {

    @Test
    void settingsTakeAnImmutableSnapshotOfMessageTemplates() {
        Map<String, String> templates = new HashMap<>();
        templates.put("messages.player-join", "{player} joined");

        ConfigManager.Settings settings = new ConfigManager.Settings(
                "token", "12345678901234567", true, true, templates);
        templates.put("messages.player-join", "changed externally");

        assertEquals("{player} joined", settings.messages().get("messages.player-join"));
        assertThrows(UnsupportedOperationException.class,
                () -> settings.messages().put("messages.player-leave", "{player} left"));
    }

    @Test
    void parsesBotPresenceAndPreservesItInTheSnapshot() {
        YamlConfiguration config = ConfigDefaults.defaultConfig();
        YamlConfiguration messages = ConfigDefaults.defaultMessages();
        YamlConfiguration events = ConfigDefaults.defaultEvents();
        YamlConfiguration advanced = ConfigDefaults.defaultAdvanced();
        config.set("discord.bot-token", "synthetic-valid-bot-token-12345");
        config.set("discord.channel-id", "123456789012345678");
        advanced.set("bot-presence.status", "dnd");
        advanced.set("bot-presence.activity", "watching");
        advanced.set("bot-presence.text", "%online% players on %server%");

        ConfigManager.Candidate candidate = new ConfigManager(null).candidateFromModular(
                config, messages, events, advanced, null);

        assertEquals(java.util.List.of(), candidate.errors());
        ConfigManager.BotPresenceSettings expected = new ConfigManager.BotPresenceSettings(
                "dnd", "watching", "%online% players on %server%", "");
        assertEquals(expected, candidate.settings().botPresence());
        assertEquals(expected, candidate.snapshot().botPresence());
        assertEquals(expected, candidate.snapshot().toSettings().botPresence());
    }

    @Test
    void rejectsUnsupportedBotPresenceValues() {
        YamlConfiguration config = ConfigDefaults.defaultConfig();
        YamlConfiguration messages = ConfigDefaults.defaultMessages();
        YamlConfiguration events = ConfigDefaults.defaultEvents();
        YamlConfiguration advanced = ConfigDefaults.defaultAdvanced();
        config.set("discord.bot-token", "synthetic-valid-bot-token-12345");
        config.set("discord.channel-id", "123456789012345678");
        advanced.set("bot-presence.status", "busy");

        ConfigManager.Candidate candidate = new ConfigManager(null).candidateFromModular(
                config, messages, events, advanced, null);

        assertEquals(1, candidate.errors().size());
        assertTrue(candidate.errors().get(0).contains("bot-presence.status"));
    }

    @Test
    void requiresAValidUrlForStreamingActivity() {
        YamlConfiguration config = ConfigDefaults.defaultConfig();
        YamlConfiguration messages = ConfigDefaults.defaultMessages();
        YamlConfiguration events = ConfigDefaults.defaultEvents();
        YamlConfiguration advanced = ConfigDefaults.defaultAdvanced();
        config.set("discord.bot-token", "synthetic-valid-bot-token-12345");
        config.set("discord.channel-id", "123456789012345678");
        advanced.set("bot-presence.activity", "streaming");
        advanced.set("bot-presence.stream-url", "https://");

        ConfigManager.Candidate candidate = new ConfigManager(null).candidateFromModular(
                config, messages, events, advanced, null);

        assertTrue(candidate.errors().stream()
                .anyMatch(error -> error.contains("bot-presence.stream-url")));
    }
}
