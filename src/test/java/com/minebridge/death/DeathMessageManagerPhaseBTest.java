package com.minebridge.death;

import com.minebridge.config.ConfigManager;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.WebhookService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.data.DataObject;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.Timeout;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeathMessageManagerPhaseBTest {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final String BOT_TOKEN = "synthetic-test-bot-token-12345";
    private static final String CHANNEL_ID = "123456789012345678";
    private static final String WEBHOOK_URL =
            "https://discord.com/api/webhooks/123456789012345678/test-webhook-token";

    private static final class RecordingCallFactory implements Call.Factory {
        final List<String> bodies = new ArrayList<>();

        @Override
        public Call newCall(Request request) {
            try {
                if (request.body() != null) {
                    Buffer buffer = new Buffer();
                    request.body().writeTo(buffer);
                    bodies.add(buffer.readUtf8());
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return new Call() {
                @Override public Request request() { return request; }
                @Override public Response execute() {
                    return new Response.Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(204)
                            .message("No Content")
                            .body(ResponseBody.create("", JSON_MEDIA))
                            .build();
                }
                @Override public void enqueue(Callback cb) { throw new UnsupportedOperationException(); }
                @Override public void cancel() {}
                @Override public boolean isExecuted() { return true; }
                @Override public boolean isCanceled() { return false; }
                @Override public Timeout timeout() { return Timeout.NONE; }
                @Override public Call clone() { return this; }
            };
        }
    }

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
        try (var stream = DeathMessageManagerPhaseBTest.class.getResourceAsStream(resource)) {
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

    private static DamageSource mockDamageSource() {
        return (DamageSource) Proxy.newProxyInstance(
                DamageSource.class.getClassLoader(),
                new Class<?>[]{DamageSource.class},
                (p, m, a) -> null);
    }

    private static Player mockVictim(String name, UUID uuid) {
        DamageSource source = mockDamageSource();
        EntityDamageEvent fallEvent = new EntityDamageEvent(
                (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class}, (p, m, a) -> null),
                EntityDamageEvent.DamageCause.FALL,
                source,
                10.0);
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> name;
                    case "getUniqueId" -> uuid;
                    case "getLastDamageCause" -> fallEvent;
                    case "getKiller" -> null;
                    default -> null;
                });
    }

    @Test
    void mb004FeaturesDeathsFalseSuppressesBothMinecraftAndDiscordEvenWhenEventsEnabled() throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        cfg.set("features.deaths", false);

        ConfigManager config = commitModular(cfg, bundled("/messages.yml"), bundled("/events.yml"), bundled("/advanced.yml"));
        List<Object> sent = new ArrayList<>();
        List<String> mcBroadcasts = new ArrayList<>();
        DeathMessageManager manager = new DeathMessageManager(
                null,
                config,
                new DiscordEventNotifier(connectedBot(config, sent), config),
                mcBroadcasts::add);

        Player victim = mockVictim("Steve", UUID.randomUUID());
        PlayerDeathEvent event = new PlayerDeathEvent(
                victim, mockDamageSource(), List.of(), 0, "Steve fell from a high place");
        manager.handleDeath(event);

        assertEquals("Steve fell from a high place", event.getDeathMessage());
        assertTrue(mcBroadcasts.isEmpty(), "features.deaths=false must suppress custom MC broadcast");
        assertTrue(sent.isEmpty(), "features.deaths=false must suppress Discord death notification");
    }

    @Test
    void mb009DeathsDiscordEmbedToggleWorksInBothBotAndWebhookModes() throws Exception {
        // 1. BOT mode with deaths.discord.embed=false -> plain text, deaths.minecraft.enabled=true -> MC broadcast
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        cfg.set("features.deaths", true);

        YamlConfiguration evt = bundled("/events.yml");
        evt.set("player-events.enabled", false); // MB-003 isolation check!
        evt.set("player-events.embeds.enabled", false);
        evt.set("deaths.enabled", true);
        evt.set("deaths.discord.embed", false);
        evt.set("deaths.minecraft.enabled", true);

        ConfigManager botConfig = commitModular(cfg, bundled("/messages.yml"), evt, bundled("/advanced.yml"));
        List<Object> botSent = new ArrayList<>();
        List<String> mcBroadcasts = new ArrayList<>();
        DeathMessageManager botManager = new DeathMessageManager(
                null,
                botConfig,
                new DiscordEventNotifier(connectedBot(botConfig, botSent), botConfig),
                mcBroadcasts::add);

        Player alex = mockVictim("Alex", UUID.randomUUID());
        PlayerDeathEvent botDeath = new PlayerDeathEvent(
                alex, mockDamageSource(), List.of(), 0, "Alex fell");
        botManager.handleDeath(botDeath);

        assertNull(botDeath.getDeathMessage(), "Custom death broadcast should suppress vanilla death message");
        assertEquals(1, mcBroadcasts.size());
        assertEquals(1, botSent.size());
        assertTrue(botSent.get(0) instanceof CharSequence, "deaths.discord.embed=false must send plain text in BOT mode");
        assertTrue(botSent.get(0).toString().contains("Alex"));

        // 2. WEBHOOK mode with deaths.discord.embed=false -> plain content payload (no embeds)
        cfg.set("discord.mode", "WEBHOOK");
        cfg.set("discord.webhook.url", WEBHOOK_URL);
        ConfigManager webhookConfig = commitModular(cfg, bundled("/messages.yml"), evt, bundled("/advanced.yml"));
        RecordingCallFactory calls = new RecordingCallFactory();
        WebhookService webhook = new WebhookService(webhookConfig, calls, m -> {}, m -> {});
        DeathMessageManager webhookManager = new DeathMessageManager(
                null,
                webhookConfig,
                new DiscordEventNotifier(webhook, webhookConfig),
                mcBroadcasts::add);

        Player steve = mockVictim("Steve", UUID.randomUUID());
        webhookManager.handleDeath(new PlayerDeathEvent(
                steve, mockDamageSource(), List.of(), 0, "Steve fell"));
        webhook.processOutgoing();

        assertEquals(1, calls.bodies.size());
        DataObject json = DataObject.fromJson(calls.bodies.get(0));
        assertTrue(json.hasKey("content"), "deaths.discord.embed=false must send webhook text content");
        assertTrue(json.getString("content").contains("Steve"));
        assertFalse(json.hasKey("embeds"), "deaths.discord.embed=false must not attach embeds");

        // 3. WEBHOOK mode with deaths.discord.embed=true -> embed payload
        evt.set("deaths.discord.embed", true);
        webhookConfig.commit(webhookConfig.candidateFromModular(cfg, bundled("/messages.yml"), evt, bundled("/advanced.yml"), null));
        Player notch = mockVictim("Notch", UUID.randomUUID());
        webhookManager.handleDeath(new PlayerDeathEvent(
                notch, mockDamageSource(), List.of(), 0, "Notch fell"));
        webhook.processOutgoing();

        assertEquals(2, calls.bodies.size());
        DataObject embedJson = DataObject.fromJson(calls.bodies.get(1));
        assertTrue(embedJson.hasKey("embeds"));
        assertEquals(1, embedJson.getArray("embeds").length());

        // Also check BOT mode embed=true case
        evt.set("deaths.discord.embed", true);
        botConfig.commit(botConfig.candidateFromModular(
                cfgWithBot(cfg), bundled("/messages.yml"), evt, bundled("/advanced.yml"), null));
        Player herobrine = mockVictim("Herobrine", UUID.randomUUID());
        botManager.handleDeath(new PlayerDeathEvent(
                herobrine, mockDamageSource(), List.of(), 0, "Herobrine fell"));
        assertEquals(2, botSent.size());
        assertTrue(botSent.get(1) instanceof net.dv8tion.jda.api.utils.messages.MessageCreateData data
                        && !data.getEmbeds().isEmpty(),
                "deaths.discord.embed=true must send MessageEmbed in BOT mode");
    }

    private static YamlConfiguration cfgWithBot(YamlConfiguration source) throws Exception {
        YamlConfiguration copy = bundled("/config.yml");
        copy.set("discord.mode", "BOT");
        copy.set("discord.bot-token", source.getString("discord.bot-token"));
        copy.set("discord.channel-id", source.getString("discord.channel-id"));
        copy.set("features.deaths", true);
        return copy;
    }
}
