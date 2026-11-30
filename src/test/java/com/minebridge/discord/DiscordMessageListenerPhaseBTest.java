package com.minebridge.discord;

import com.minebridge.config.ConfigManager;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordMessageListenerPhaseBTest {

    private static final String BOT_TOKEN = "synthetic-test-bot-token-12345";
    private static final String CHANNEL_ID = "123456789012345678";

    private static YamlConfiguration bundled(String resource) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = DiscordMessageListenerPhaseBTest.class.getResourceAsStream(resource)) {
            assertNotNull(stream);
            yaml.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return yaml;
    }

    private static ConfigManager commitModular(boolean showAttachments) throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);

        YamlConfiguration adv = bundled("/advanced.yml");
        adv.set("formatting.discord-to-minecraft.show-attachments", showAttachments);

        ConfigManager manager = new ConfigManager(null);
        var candidate = manager.candidateFromModular(
                cfg, bundled("/messages.yml"), bundled("/events.yml"), adv, null);
        assertTrue(candidate.valid(), candidate.errors().toString());
        manager.commit(candidate);
        return manager;
    }

    private static JDA connectedJda() {
        return (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(),
                new Class<?>[]{JDA.class},
                (proxy, method, args) -> "getStatus".equals(method.getName()) ? JDA.Status.CONNECTED : null);
    }

    private static MessageReceivedEvent mockDiscordMessageEvent(
            JDA jda,
            String content,
            List<Message.Attachment> attachments) {
        User author = (User) Proxy.newProxyInstance(
                User.class.getClassLoader(),
                new Class<?>[]{User.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isBot" -> false;
                    case "getId" -> "998877665544332211";
                    case "getEffectiveName", "getName" -> "DiscordUser";
                    default -> null;
                });
        Member member = (Member) Proxy.newProxyInstance(
                Member.class.getClassLoader(),
                new Class<?>[]{Member.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getEffectiveName" -> "DiscordUser";
                    case "getNickname" -> null;
                    default -> null;
                });
        MessageChannelUnion channel = (MessageChannelUnion) Proxy.newProxyInstance(
                MessageChannelUnion.class.getClassLoader(),
                new Class<?>[]{MessageChannelUnion.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getId" -> CHANNEL_ID;
                    case "getName" -> "general";
                    case "getType" -> net.dv8tion.jda.api.entities.channel.ChannelType.TEXT;
                    default -> null;
                });
        Message message = (Message) Proxy.newProxyInstance(
                Message.class.getClassLoader(),
                new Class<?>[]{Message.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getContentDisplay" -> content;
                    case "getAttachments" -> attachments;
                    case "isWebhookMessage" -> false;
                    case "isFromGuild" -> true;
                    case "getAuthor" -> author;
                    case "getMember" -> member;
                    case "getChannel" -> channel;
                    case "getIdLong" -> 100L;
                    default -> null;
                });
        return new MessageReceivedEvent(jda, 1L, message);
    }

    private static Message.Attachment attachment(String filename) {
        return new Message.Attachment(
                42L,
                "https://cdn.discordapp.com/attachments/1/2/" + filename,
                "https://media.discordapp.net/attachments/1/2/" + filename,
                filename,
                "image/png",
                null,
                1024,
                64,
                64,
                false,
                null,
                0.0,
                null);
    }

    @Test
    void mb006EnforcesShowAttachmentsIndependentlyWhilePreservingLinks() throws Exception {
        // 1. show-attachments: true -> includes [screenshot.png] AND preserves URLs
        ConfigManager enabledConfig = commitModular(true);
        List<String> enabledBroadcasts = new ArrayList<>();
        JDA enabledJda = connectedJda();
        DiscordService enabledService = new DiscordService(
                null, enabledConfig, ignored -> enabledJda, m -> {}, m -> {}, enabledBroadcasts::add);
        assertTrue(enabledService.start());
        enabledService.onGatewayReady(enabledJda);

        DiscordMessageListener enabledListener = new DiscordMessageListener(enabledService);
        enabledListener.onMessageReceived(mockDiscordMessageEvent(
                enabledJda,
                "Check https://example.com/guide",
                List.of(attachment("screenshot.png"))));

        assertEquals(1, enabledBroadcasts.size());
        assertTrue(enabledBroadcasts.get(0).contains("https://example.com/guide"));
        assertTrue(enabledBroadcasts.get(0).contains("[screenshot.png]"));

        // 2. show-attachments: false -> omits [screenshot.png] AND still preserves URLs
        ConfigManager disabledConfig = commitModular(false);
        List<String> disabledBroadcasts = new ArrayList<>();
        JDA disabledJda = connectedJda();
        DiscordService disabledService = new DiscordService(
                null, disabledConfig, ignored -> disabledJda, m -> {}, m -> {}, disabledBroadcasts::add);
        assertTrue(disabledService.start());
        disabledService.onGatewayReady(disabledJda);

        DiscordMessageListener disabledListener = new DiscordMessageListener(disabledService);
        disabledListener.onMessageReceived(mockDiscordMessageEvent(
                disabledJda,
                "Check <https://example.com/guide>",
                List.of(attachment("screenshot.png"))));

        assertEquals(1, disabledBroadcasts.size());
        assertTrue(disabledBroadcasts.get(0).contains("https://example.com/guide"),
                "URL must still be preserved when show-attachments=false");
        assertFalse(disabledBroadcasts.get(0).contains("[screenshot.png]"),
                "Attachment badge must be omitted when show-attachments=false");

        // 3. Attachment-only message with show-attachments: false -> suppressed cleanly (no empty message)
        disabledListener.onMessageReceived(mockDiscordMessageEvent(
                disabledJda,
                "",
                List.of(attachment("only-image.png"))));
        assertEquals(1, disabledBroadcasts.size(), "Attachment-only message must be ignored when show-attachments=false");

        // 4. Plain message without attachments or links -> delivered cleanly
        disabledListener.onMessageReceived(mockDiscordMessageEvent(
                disabledJda,
                "hello world",
                List.of()));
        assertEquals(2, disabledBroadcasts.size());
        assertTrue(disabledBroadcasts.get(1).contains("hello world"));

        // 5. Formatter Options.showLinks retains binary compatibility without stripping links when false
        DiscordToMinecraftFormatter.Options legacyFalseLinks = new DiscordToMinecraftFormatter.Options(
                true, true, true, true, true, true, false);
        assertEquals("See https://example.com", DiscordToMinecraftFormatter.format("See <https://example.com>", legacyFalseLinks));
    }
}
