package com.minebridge.achievement;

import com.minebridge.config.ConfigManager;
import com.minebridge.discord.DiscordEmbedFactory;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import org.bukkit.NamespacedKey;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementDisplay;
import org.bukkit.advancement.AdvancementDisplayType;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdvancementAnnouncementManagerPhaseBTest {

    private static final String BOT_TOKEN = "synthetic-test-bot-token-12345";
    private static final String CHANNEL_ID = "123456789012345678";

    private static DiscordService connectedBot(ConfigManager config, List<Object> sentPayloads) {
        JDA mockJda = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(),
                new Class<?>[]{JDA.class},
                (proxy, method, args) -> {
                    if ("getStatus".equals(method.getName())) {
                        return JDA.Status.CONNECTED;
                    }
                    if ("getTextChannelById".equals(method.getName())) {
                        return Proxy.newProxyInstance(
                                TextChannel.class.getClassLoader(),
                                new Class<?>[]{TextChannel.class},
                                (cp, cm, ca) -> {
                                    if ("sendMessage".equals(cm.getName()) || "sendMessageEmbeds".equals(cm.getName())) {
                                        if (ca != null && ca.length > 0) {
                                            sentPayloads.add(ca[0]);
                                        }
                                        return Proxy.newProxyInstance(
                                                MessageCreateAction.class.getClassLoader(),
                                                new Class<?>[]{MessageCreateAction.class},
                                                (mp, mm, ma) -> {
                                                    if ("queue".equals(mm.getName())) {
                                                        if (ma != null && ma.length > 0 && ma[0] instanceof Consumer<?> cb) {
                                                            cb.accept(null);
                                                        }
                                                        return null;
                                                    }
                                                    return mp;
                                                });
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
        DiscordService service = new DiscordService(null, config, ignored -> mockJda, m -> {}, m -> {});
        assertTrue(service.start());
        service.onGatewayReady(mockJda);
        return service;
    }

    private static YamlConfiguration bundled(String resource) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = AdvancementAnnouncementManagerPhaseBTest.class.getResourceAsStream(resource)) {
            assertNotNull(stream);
            yaml.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return yaml;
    }

    private static ConfigManager commitModular(
            YamlConfiguration config, YamlConfiguration messages, YamlConfiguration events, YamlConfiguration advanced) {
        ConfigManager manager = new ConfigManager(null);
        var candidate = manager.candidateFromModular(config, messages, events, advanced, null);
        assertTrue(candidate.valid(), candidate.errors().toString());
        manager.commit(candidate);
        return manager;
    }

    private static Player mockPlayer(String name, UUID uuid) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> name;
                    case "getUniqueId" -> uuid;
                    default -> null;
                });
    }

    private static Advancement mockAdvancement(
            String keyPath, String title, String description, AdvancementDisplayType displayType) {
        NamespacedKey key = NamespacedKey.minecraft(keyPath);
        AdvancementDisplay display = (AdvancementDisplay) Proxy.newProxyInstance(
                AdvancementDisplay.class.getClassLoader(),
                new Class<?>[]{AdvancementDisplay.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getTitle" -> title;
                    case "getDescription" -> description;
                    case "getType" -> displayType;
                    case "shouldShowToast", "shouldAnnounceChat" -> true;
                    case "isHidden" -> false;
                    default -> null;
                });
        return (Advancement) Proxy.newProxyInstance(
                Advancement.class.getClassLoader(),
                new Class<?>[]{Advancement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getKey" -> key;
                    case "getDisplay" -> display;
                    case "getCriteria" -> List.of("done");
                    default -> null;
                });
    }

    @Test
    void mb004FeaturesAdvancementsFalseSuppressesBothMinecraftAndDiscord() throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        cfg.set("features.advancements", false);

        YamlConfiguration evt = bundled("/events.yml");
        evt.set("advancements.minecraft.enabled", true);
        evt.set("advancements.discord.enabled", true);

        ConfigManager config = commitModular(cfg, bundled("/messages.yml"), evt, bundled("/advanced.yml"));
        List<Object> sent = new ArrayList<>();
        List<String> mcBroadcasts = new ArrayList<>();
        AdvancementAnnouncementManager manager = new AdvancementAnnouncementManager(
                null,
                config,
                new DiscordEventNotifier(connectedBot(config, sent), config),
                new AdvancementAnnouncementDeduplicator(),
                mcBroadcasts::add);

        Player steve = mockPlayer("Steve", UUID.randomUUID());
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                steve, mockAdvancement("story/mine_diamond", "Diamonds!", "Acquire diamonds", AdvancementDisplayType.TASK)));

        assertTrue(mcBroadcasts.isEmpty(), "features.advancements=false must suppress MC broadcast");
        assertTrue(sent.isEmpty(), "features.advancements=false must suppress Discord notification");
    }

    @Test
    void mb009EnforcesMinecraftBroadcastToggleAndPreservesCategoryColorsUnderDefaultEventsYml() throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        cfg.set("features.advancements", true);

        YamlConfiguration msg = bundled("/messages.yml");
        msg.set("advancements.normal", "[MC-Adv] {player} -> {title}");
        msg.set("advancements.challenge", "[MC-Chal] {player} -> {title}");

        YamlConfiguration evt = bundled("/events.yml");
        // Verify MB-003 isolation too: disabling player-events must not block advancements
        evt.set("player-events.enabled", false);
        evt.set("player-events.embeds.enabled", false);
        evt.set("advancements.enabled", true);
        evt.set("advancements.minecraft.enabled", true);
        evt.set("advancements.discord.enabled", true);
        // Bundled events.yml uses #3498DB as generic default color
        assertEquals("#3498DB", evt.getString("advancements.discord.color"));

        ConfigManager config = commitModular(cfg, msg, evt, bundled("/advanced.yml"));
        List<Object> sent = new ArrayList<>();
        List<String> mcBroadcasts = new ArrayList<>();
        AdvancementAnnouncementManager manager = new AdvancementAnnouncementManager(
                null,
                config,
                new DiscordEventNotifier(connectedBot(config, sent), config),
                new AdvancementAnnouncementDeduplicator(),
                mcBroadcasts::add);

        Player p1 = mockPlayer("Alice", UUID.randomUUID());
        // Nether advancement -> Nether category color (not overwritten by #3498DB default!)
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                p1, mockAdvancement("nether/return_to_sender", "Return to Sender", "Destroy a Ghast", AdvancementDisplayType.CHALLENGE)));

        // End advancement -> End category color
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                p1, mockAdvancement("end/kill_dragon", "Free the End", "Defeat the Ender Dragon", AdvancementDisplayType.TASK)));

        // Adventure advancement
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                p1, mockAdvancement("adventure/adventuring_time", "Adventuring Time", "Discover every biome", AdvancementDisplayType.CHALLENGE)));

        // Husbandry advancement
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                p1, mockAdvancement("husbandry/balanced_diet", "A Balanced Diet", "Eat everything", AdvancementDisplayType.CHALLENGE)));

        assertEquals(4, mcBroadcasts.size(), "advancements.minecraft.enabled=true should broadcast all 4");
        assertTrue(mcBroadcasts.get(0).contains("[MC-Chal] Alice -> Return to Sender"));
        assertTrue(mcBroadcasts.get(1).contains("[MC-Adv] Alice -> Free the End"));

        assertEquals(4, sent.size());
        List<MessageEmbed> embeds = sent.stream()
                .map(payload -> ((net.dv8tion.jda.api.utils.messages.MessageCreateData) payload).getEmbeds().get(0))
                .toList();
        MessageEmbed netherEmbed = embeds.get(0);
        MessageEmbed endEmbed = embeds.get(1);
        MessageEmbed adventureEmbed = embeds.get(2);
        MessageEmbed husbandryEmbed = embeds.get(3);

        // Assert exact category colors rather than generic #3498DB
        assertEquals(DiscordEmbedFactory.categoryColor(AdvancementCategory.NETHER, true),
                netherEmbed.getColorRaw() & 0xFFFFFF);
        assertEquals(DiscordEmbedFactory.categoryColor(AdvancementCategory.END, false),
                endEmbed.getColorRaw() & 0xFFFFFF);
        assertEquals(DiscordEmbedFactory.categoryColor(AdvancementCategory.ADVENTURE, true),
                adventureEmbed.getColorRaw() & 0xFFFFFF);
        assertEquals(DiscordEmbedFactory.categoryColor(AdvancementCategory.HUSBANDRY, true),
                husbandryEmbed.getColorRaw() & 0xFFFFFF);
        assertNotEquals(Color.decode("#3498DB").getRGB() & 0xFFFFFF, netherEmbed.getColorRaw() & 0xFFFFFF);
        assertNotEquals(netherEmbed.getColorRaw() & 0xFFFFFF, endEmbed.getColorRaw() & 0xFFFFFF);

        // Toggle advancements.minecraft.enabled=false -> no MC broadcast, Discord still delivers
        evt.set("advancements.minecraft.enabled", false);
        // Set explicit custom hex color -> overrides category colors
        evt.set("advancements.discord.color", "#FF5500");
        config.commit(config.candidateFromModular(cfg, msg, evt, bundled("/advanced.yml"), null));

        Player p2 = mockPlayer("Bob", UUID.randomUUID());
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                p2, mockAdvancement("nether/uneasy_alliance", "Uneasy Alliance", "Rescue a Ghast", AdvancementDisplayType.CHALLENGE)));

        assertEquals(4, mcBroadcasts.size(), "advancements.minecraft.enabled=false must suppress MC broadcast");
        assertEquals(5, sent.size());
        MessageEmbed customColorEmbed = ((net.dv8tion.jda.api.utils.messages.MessageCreateData) sent.get(4)).getEmbeds().get(0);
        assertEquals(0xFF5500, customColorEmbed.getColorRaw() & 0xFFFFFF);

        // Invalid hex is rejected safely at config validation, and zero color falls back to category color
        evt.set("advancements.discord.color", "not-a-hex-color");
        assertFalse(config.candidateFromModular(cfg, msg, evt, bundled("/advanced.yml"), null).valid());

        evt.set("advancements.discord.color", "#000000");
        config.commit(config.candidateFromModular(cfg, msg, evt, bundled("/advanced.yml"), null));
        Player p3 = mockPlayer("Charlie", UUID.randomUUID());
        manager.handleAdvancement(new PlayerAdvancementDoneEvent(
                p3, mockAdvancement("nether/find_fortress", "A Terrible Fortress", "Enter a Nether Fortress", AdvancementDisplayType.TASK)));
        assertEquals(6, sent.size());
        MessageEmbed zeroColorEmbed = ((net.dv8tion.jda.api.utils.messages.MessageCreateData) sent.get(5)).getEmbeds().get(0);
        assertEquals(DiscordEmbedFactory.categoryColor(AdvancementCategory.NETHER, false),
                zeroColorEmbed.getColorRaw() & 0xFFFFFF);
    }
}
