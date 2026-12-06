package com.minebridge.config;

import com.minebridge.achievement.AdvancementCategory;
import com.minebridge.death.DeathCategory;
import com.minebridge.death.DeathContext;
import com.minebridge.death.DiscordDeathNotifier;
import com.minebridge.discord.DiscordEmbedFactory;
import com.minebridge.discord.DiscordEventNotifier;
import com.minebridge.discord.DiscordEventsPolicy;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.ChatMetadataService;
import com.minebridge.hook.EssentialsHook;
import com.minebridge.hook.LuckPermsHook;
import com.minebridge.hook.MultiverseHook;
import com.minebridge.hook.PlaceholderApiHook;
import com.minebridge.hook.VaultHook;
import com.minebridge.listener.ChatListener;
import com.minebridge.listener.PlayerEventListener;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.utils.data.DataArray;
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
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhaseBConfigAndEventsRegressionTest {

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
                } else {
                    bodies.add("");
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

    private record BotRecorder(DiscordService service, List<Object> sentPayloads) {}

    private static BotRecorder connectedBot(ConfigManager config) {
        List<Object> sent = new ArrayList<>();
        JDA mockJda = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(),
                new Class<?>[]{JDA.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getStatus".equals(name)) {
                        return JDA.Status.CONNECTED;
                    }
                    if ("getTextChannelById".equals(name)) {
                        return Proxy.newProxyInstance(
                                TextChannel.class.getClassLoader(),
                                new Class<?>[]{TextChannel.class},
                                (cProxy, cMethod, cArgs) -> {
                                    String cm = cMethod.getName();
                                    if ("sendMessage".equals(cm) || "sendMessageEmbeds".equals(cm)) {
                                        if (cArgs != null && cArgs.length > 0) {
                                            sent.add(cArgs[0]);
                                        }
                                        return Proxy.newProxyInstance(
                                                MessageCreateAction.class.getClassLoader(),
                                                new Class<?>[]{MessageCreateAction.class},
                                                (mProxy, mMethod, mArgs) -> {
                                                    if ("queue".equals(mMethod.getName())) {
                                                        if (mArgs != null && mArgs.length > 0 && mArgs[0] instanceof Consumer<?> cb) {
                                                            cb.accept(null);
                                                        }
                                                        return null;
                                                    }
                                                    return mProxy;
                                                });
                                    }
                                    return null;
                                });
                    }
                    return null;
                });
        DiscordService service = new DiscordService(null, config, ignored -> mockJda, msg -> {}, msg -> {});
        assertTrue(service.start());
        service.onGatewayReady(mockJda);
        return new BotRecorder(service, sent);
    }

    private static YamlConfiguration bundled(String resource) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = PhaseBConfigAndEventsRegressionTest.class.getResourceAsStream(resource)) {
            assertNotNull(stream, "Missing bundled resource: " + resource);
            yaml.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return yaml;
    }

    private static ConfigManager commitModular(
            YamlConfiguration config,
            YamlConfiguration messages,
            YamlConfiguration events,
            YamlConfiguration advanced) {
        ConfigManager manager = new ConfigManager(null);
        ConfigManager.Candidate candidate = manager.candidateFromModular(config, messages, events, advanced, null);
        assertTrue(candidate.valid(), "Expected valid modular config: " + candidate.errors());
        manager.commit(candidate);
        return manager;
    }

    private static Player mockPlayer(String name, UUID uuid, boolean playedBefore, String worldName, String displayName) {
        World mockWorld = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (p, m, a) -> "getName".equals(m.getName()) ? worldName : null);
        AtomicReference<Player> selfRef = new AtomicReference<>();
        Server mockServer = (Server) Proxy.newProxyInstance(
                Server.class.getClassLoader(),
                new Class<?>[]{Server.class},
                (p, m, a) -> "getOnlinePlayers".equals(m.getName()) ? List.of(selfRef.get()) : null);
        Player player = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> name;
                    case "getUniqueId" -> uuid;
                    case "hasPlayedBefore" -> playedBefore;
                    case "isOnline" -> true;
                    case "getWorld" -> mockWorld;
                    case "getDisplayName" -> displayName;
                    case "getServer" -> mockServer;
                    case "getMetadata" -> List.of();
                    case "hasMetadata", "hasPermission", "isOp" -> false;
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> a != null && a.length > 0 && p == a[0];
                    default -> null;
                });
        selfRef.set(player);
        return player;
    }

    // -------------------------------------------------------------------------
    // MB-003: Isolated player-events.enabled & player-events.embeds.enabled
    // -------------------------------------------------------------------------

    @Test
    void mb003DisablingPlayerEventsPreservesDeathsAdvancementsAndServerEventsAcrossAllModes() throws Exception {
        for (String mode : List.of("BOT", "WEBHOOK", "HYBRID")) {
            YamlConfiguration cfg = bundled("/config.yml");
            cfg.set("discord.mode", mode);
            cfg.set("discord.bot-token", BOT_TOKEN);
            cfg.set("discord.channel-id", CHANNEL_ID);
            cfg.set("discord.webhook.url", WEBHOOK_URL);

            YamlConfiguration msg = bundled("/messages.yml");
            YamlConfiguration evt = bundled("/events.yml");
            evt.set("player-events.enabled", false);
            evt.set("player-events.embeds.enabled", false);
            evt.set("deaths.enabled", true);
            evt.set("advancements.enabled", true);
            evt.set("server-events.enabled", true);

            YamlConfiguration adv = bundled("/advanced.yml");
            ConfigManager config = commitModular(cfg, msg, evt, adv);

            ConfigManager.DiscordEventsSettings settings = config.currentSettings().discordEvents();
            assertFalse(DiscordEventsPolicy.playerEventEnabled(settings, true, true));
            assertFalse(DiscordEventsPolicy.playerEventEnabled(settings, false, false));
            assertFalse(DiscordEventsPolicy.playerEmbedEnabled(settings));
            assertTrue(settings.enabled(), "Global event delivery should stay enabled in " + mode);
            assertTrue(settings.embedsEnabled(), "Global embeds should stay enabled in " + mode);
            assertTrue(DiscordEventsPolicy.deathEnabled(settings, DeathCategory.FALL));
            assertTrue(DiscordEventsPolicy.achievementEnabled(settings, AdvancementCategory.NETHER, false));
            assertTrue(DiscordEventsPolicy.serverEventEnabled(settings, true));

            RecordingCallFactory calls = new RecordingCallFactory();
            WebhookService webhook = new WebhookService(config, calls, m -> {}, m -> {});
            BotRecorder bot = connectedBot(config);
            DiscordEventNotifier notifier = new DiscordEventNotifier(bot.service(), webhook, config);

            // Player join must be suppressed when player-events.enabled: false
            Player alice = mockPlayer("Alice", UUID.randomUUID(), true, "world", "Alice");
            PlayerEventListener pel = new PlayerEventListener(notifier, config);
            pel.onJoin(new PlayerJoinEvent(alice, "joined"));

            // Death, advancement, and server-start embeds MUST still deliver
            new DiscordDeathNotifier(notifier).notify(
                    config.currentSettings().deathMessages(),
                    CHANNEL_ID,
                    new DeathContext("Steve", "", "fell from a high place", DeathCategory.FALL, UUID.randomUUID()),
                    "Steve fell");
            notifier.send(CHANNEL_ID, DiscordEmbedFactory.advancement(
                    "Advancement", "Destroy a Ghast", "Steve",
                    "Return to Sender", "nether", false, 0, notifier.footer(), notifier.footerIconUrl(), null),
                    UUID.randomUUID());
            notifier.send(CHANNEL_ID, DiscordEmbedFactory.serverStarted(
                    notifier.footer(), notifier.footerIconUrl()));

            for (int i = 0; i < 10; i++) {
                webhook.processOutgoing();
            }

            if ("BOT".equals(mode)) {
                assertEquals(3, bot.sentPayloads().size(), "Expected death + advancement + server start in BOT mode");
                assertEquals(0, calls.bodies.size());
            } else {
                // Both WEBHOOK and HYBRID (default eventDelivery=WEBHOOK) route events to webhook
                assertEquals(3, calls.bodies.size(), "Expected death + advancement + server start in " + mode);
                assertEquals(0, bot.sentPayloads().size());
            }
        }
    }

    @Test
    void mb003DisablingPlayerEmbedsSendsPlainTextPlayerEventsWithoutBlockingOtherEmbeds() throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);

        YamlConfiguration msg = bundled("/messages.yml");
        YamlConfiguration evt = bundled("/events.yml");
        evt.set("player-events.enabled", true);
        evt.set("player-events.embeds.enabled", false);
        evt.set("deaths.enabled", true);

        ConfigManager config = commitModular(cfg, msg, evt, bundled("/advanced.yml"));
        assertFalse(DiscordEventsPolicy.playerEmbedEnabled(config.currentSettings().discordEvents()));
        assertTrue(config.currentSettings().discordEvents().embedsEnabled());

        BotRecorder bot = connectedBot(config);
        DiscordEventNotifier notifier = new DiscordEventNotifier(bot.service(), config);

        Player bob = mockPlayer("Bob", UUID.randomUUID(), true, "world", "Bob");
        new PlayerEventListener(notifier, config).onJoin(new PlayerJoinEvent(bob, "joined"));
        new DiscordDeathNotifier(notifier).notify(
                config.currentSettings().deathMessages(),
                CHANNEL_ID,
                new DeathContext("Bob", "", "fell", DeathCategory.FALL, bob.getUniqueId()),
                "Bob fell");

        assertEquals(2, bot.sentPayloads().size());
        assertTrue(bot.sentPayloads().get(0) instanceof CharSequence, "Player join should be plain text");
        assertTrue(bot.sentPayloads().get(0).toString().contains("Bob"));
        assertTrue(bot.sentPayloads().get(1) instanceof net.dv8tion.jda.api.utils.messages.MessageCreateData data
                        && !data.getEmbeds().isEmpty(),
                "Death should still be an embed");
    }

    // -------------------------------------------------------------------------
    // MB-004: features.deaths, features.advancements, migration & integrations
    // -------------------------------------------------------------------------

    @Test
    void mb004FeatureFlagsReloadAndLegacyCompatibility(@TempDir Path tempDir) throws Exception {
        // Default bundled config has both features.deaths & features.advancements = true
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        ConfigManager manager = commitModular(cfg, bundled("/messages.yml"), bundled("/events.yml"), bundled("/advanced.yml"));
        assertTrue(manager.deathsEnabled());
        assertTrue(manager.advancementsEnabled());

        // Toggle off on reload
        cfg.set("features.deaths", false);
        cfg.set("features.advancements", false);
        ConfigManager.Candidate toggledOff = manager.candidateFromModular(
                cfg, bundled("/messages.yml"), bundled("/events.yml"), bundled("/advanced.yml"), null);
        assertTrue(toggledOff.valid());
        manager.commit(toggledOff);
        assertFalse(manager.deathsEnabled());
        assertFalse(manager.advancementsEnabled());
        assertFalse(manager.currentSettings().deathsEnabled());
        assertFalse(manager.currentSettings().advancementsEnabled());

        // Toggle back on
        cfg.set("features.deaths", true);
        cfg.set("features.advancements", true);
        ConfigManager.Candidate toggledOn = manager.candidateFromModular(
                cfg, bundled("/messages.yml"), bundled("/events.yml"), bundled("/advanced.yml"), null);
        assertTrue(toggledOn.valid());
        manager.commit(toggledOn);
        assertTrue(manager.deathsEnabled());
        assertTrue(manager.advancementsEnabled());

        // Missing legacy feature keys default cleanly to true
        YamlConfiguration bareConfig = new YamlConfiguration();
        bareConfig.set("discord.mode", "BOT");
        bareConfig.set("discord.bot-token", BOT_TOKEN);
        bareConfig.set("discord.channel-id", CHANNEL_ID);
        bareConfig.set("features.chat-relay", true);
        bareConfig.set("features.join-leave-notifications", true);
        bareConfig.set("features.server-status", true);
        bareConfig.set("features.player-list", true);
        ConfigManager.Candidate bare = manager.candidateFromModular(bareConfig, null, null, null, null);
        assertTrue(bare.valid(), bare.errors().toString());
        assertTrue(bare.settings().deathsEnabled());
        assertTrue(bare.settings().advancementsEnabled());

        // Legacy migration preserves death-messages.enabled & achievements.enabled into features.deaths/advancements
        File folder = tempDir.toFile();
        Files.writeString(tempDir.resolve("config.yml"), """
                discord:
                  mode: BOT
                  bot-token: "%s"
                  channel-id: "%s"
                death-messages:
                  enabled: false
                achievements:
                  enabled: false
                features:
                  chat-relay: true
                """.formatted(BOT_TOKEN, CHANNEL_ID), StandardCharsets.UTF_8);
        ConfigMigrationManager.MigrationResult migration =
                ConfigMigrationManager.migrate(folder, m -> {}, m -> {});
        assertTrue(migration.migrated());
        YamlConfiguration migratedCfg = YamlConfiguration.loadConfiguration(tempDir.resolve("config.yml").toFile());
        assertFalse(migratedCfg.getBoolean("features.deaths", true));
        assertFalse(migratedCfg.getBoolean("features.advancements", true));
    }

    @Test
    void mb004IntegrationsSettingsGateHooksDynamicallyAndSafely() throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        YamlConfiguration adv = bundled("/advanced.yml");
        adv.set("integrations.luckperms.enabled", true);
        adv.set("integrations.vault.enabled", false);
        adv.set("integrations.essentials.enabled", false);
        adv.set("integrations.multiverse.enabled", false);
        adv.set("integrations.placeholderapi.enabled", false);

        ConfigManager manager = commitModular(cfg, bundled("/messages.yml"), bundled("/events.yml"), adv);

        LuckPermsHook lp = new LuckPermsHook(() -> true, (p, u) -> "[LP] ", (p, u) -> " [Suffix]");
        VaultHook vault = new VaultHook(() -> true, (p, w) -> "[Vault] ", (p, w) -> " [VSuf]", p -> "admin");
        EssentialsHook ess = new EssentialsHook(() -> true, p -> "NickBob");
        MultiverseHook mv = new MultiverseHook(() -> true, w -> "Overworld Alias");
        PlaceholderApiHook papi = new PlaceholderApiHook(() -> true, (p, text) -> text.replace("%rank%", "VIP"));

        ChatMetadataService service = new ChatMetadataService(
                lp, vault, ess, mv, papi, msg -> {}, manager::integrations);

        Player player = mockPlayer("Alex", UUID.randomUUID(), true, "world", "AlexDisplay");
        // LuckPerms enabled -> active
        assertEquals("[LP] ", service.getPrefix(player));
        assertEquals(" [Suffix]", service.getSuffix(player));
        // Vault disabled -> cannot act as fallback even when LuckPerms disabled
        adv.set("integrations.luckperms.enabled", false);
        manager.commit(manager.candidateFromModular(cfg, bundled("/messages.yml"), bundled("/events.yml"), adv, null));
        assertEquals("", service.getPrefix(player));
        assertEquals("", service.getSuffix(player));
        // Essentials disabled -> falls back to Bukkit display name
        assertEquals("AlexDisplay", service.getNickname(player));
        // Multiverse disabled -> falls back to raw Bukkit world name
        assertEquals("world", service.getWorldAlias(player));
        // PlaceholderAPI disabled -> template untouched
        assertEquals("Rank: %rank%", service.applyPlaceholders(player, "Rank: %rank%"));

        // Missing third-party plugin when enabled in YAML must never crash
        adv.set("integrations.vault.enabled", true);
        adv.set("integrations.essentials.enabled", true);
        adv.set("integrations.multiverse.enabled", true);
        adv.set("integrations.placeholderapi.enabled", true);
        manager.commit(manager.candidateFromModular(cfg, bundled("/messages.yml"), bundled("/events.yml"), adv, null));
        ChatMetadataService absentPluginsService = new ChatMetadataService(
                new LuckPermsHook(() -> false, (p, u) -> "[LP]"),
                new VaultHook(() -> false, (p, w) -> "[V]", (p, w) -> "", p -> ""),
                new EssentialsHook(() -> false, p -> "EssNick"),
                new MultiverseHook(() -> false, w -> "MV"),
                new PlaceholderApiHook(() -> false, (p, t) -> "replaced"),
                msg -> {},
                manager::integrations);
        assertEquals("", absentPluginsService.getPrefix(player));
        assertEquals("AlexDisplay", absentPluginsService.getNickname(player));
        assertEquals("world", absentPluginsService.getWorldAlias(player));
        assertEquals("%rank%", absentPluginsService.applyPlaceholders(player, "%rank%"));
    }

    // -------------------------------------------------------------------------
    // MB-005: Message templates, join/first-join/leave embeds & injection safety
    // -------------------------------------------------------------------------

    @Test
    void mb005WiresWebhookTemplateFirstJoinCustomEmbedsAndPreventsPlaceholderInjection() throws Exception {
        // 1. WEBHOOK chat uses chat.minecraft-to-discord-webhook + sanitizes user {message}
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "WEBHOOK");
        cfg.set("discord.channel-id", CHANNEL_ID);
        cfg.set("discord.webhook.url", WEBHOOK_URL);
        cfg.set("server.name", "SMP");

        YamlConfiguration msg = bundled("/messages.yml");
        msg.set("chat.minecraft-to-discord-webhook", "[{world_alias}] {message} (%rank%)");
        msg.set("player.first-join", "Welcome {prefix}{player} from {world_alias}!");
        msg.set("player.join", "Custom join: {prefix}{nickname} entered {world}");
        msg.set("player.leave", "Custom leave: {player}{suffix} exited");

        YamlConfiguration evt = bundled("/events.yml");
        evt.set("player-events.enabled", true);
        evt.set("player-events.join", true);
        evt.set("player-events.leave", true);
        evt.set("player-events.first-join", true);
        evt.set("player-events.embeds.enabled", true);

        ConfigManager config = commitModular(cfg, msg, evt, bundled("/advanced.yml"));

        LuckPermsHook lp = new LuckPermsHook(() -> true, (p, u) -> "[Mod] ", (p, u) -> " *");
        MultiverseHook mv = new MultiverseHook(() -> true, w -> "MainWorld");
        PlaceholderApiHook papi = new PlaceholderApiHook(
                () -> true,
                (p, text) -> text.replace("%rank%", "Champion"));
        ChatMetadataService metadata = new ChatMetadataService(lp, null, null, mv, papi);

        RecordingCallFactory calls = new RecordingCallFactory();
        WebhookService webhook = new WebhookService(config, calls, m -> {}, m -> {});
        Player steve = mockPlayer("Steve", UUID.randomUUID(), false, "world", "Stevie");

        ChatListener chatListener = new ChatListener(null, null, webhook, config, metadata);
        // User types literal {world_alias}, {prefix}, %rank%, @everyone -> must NEVER be expanded!
        chatListener.onPlayerChat(new AsyncPlayerChatEvent(
                true, steve, "literal {prefix} {world_alias} %rank% @everyone", new java.util.HashSet<>(Set.of(steve))));
        webhook.processOutgoing();

        assertEquals(1, calls.bodies.size());
        DataObject webhookChatJson = DataObject.fromJson(calls.bodies.get(0));
        String content = webhookChatJson.getString("content");
        assertTrue(content.startsWith("[MainWorld] "), "Expected webhook template {world_alias}: " + content);
        assertTrue(content.contains("Champion"), "Expected PAPI resolved on template: " + content);
        assertTrue(content.contains("literal {prefix} {world\\_alias} %rank%"),
                "User message tokens must remain literal (not expanded): " + content);
        assertFalse(content.contains("@everyone"),
                "User @everyone mention must be neutralized: " + content);
        assertTrue(content.contains("@\u200beveryone"),
                "Expected zero-width-space neutralized mention: " + content);
        assertFalse(content.contains("Mod]  [Mod]"), "User {prefix} must not expand");

        // 2. First join uses player.first-join + renders embed description
        DiscordEventNotifier notifier = new DiscordEventNotifier(webhook, config);
        PlayerEventListener pel = new PlayerEventListener(notifier, config, null, metadata);
        UUID newbieId = UUID.randomUUID();
        Player newbie = mockPlayer("Newbie", newbieId, false, "world", "Newbie");
        pel.onJoin(new PlayerJoinEvent(newbie, "joined"));
        webhook.processOutgoing();

        assertEquals(2, calls.bodies.size());
        DataObject firstJoinEmbed = DataObject.fromJson(calls.bodies.get(1)).getArray("embeds").getObject(0);
        assertEquals("Welcome \\[Mod\\] Newbie from MainWorld!", firstJoinEmbed.getString("description"));

        // 3. Returning join & leave render customized player.join / player.leave descriptions
        Player veteran = mockPlayer("Veteran", UUID.randomUUID(), true, "world_nether", "VetDisplay");
        pel.onJoin(new PlayerJoinEvent(veteran, "joined"));
        pel.onQuit(new PlayerQuitEvent(veteran, "quit"));
        for (int i = 0; i < 10; i++) {
            webhook.processOutgoing();
        }

        assertEquals(4, calls.bodies.size());
        DataObject joinEmbed = DataObject.fromJson(calls.bodies.get(2)).getArray("embeds").getObject(0);
        assertEquals("Custom join: \\[Mod\\] VetDisplay entered world\\_nether", joinEmbed.getString("description"));
        DataObject leaveEmbed = DataObject.fromJson(calls.bodies.get(3)).getArray("embeds").getObject(0);
        assertEquals("Custom leave: Veteran \\* exited", leaveEmbed.getString("description"));
    }

    @Test
    void mb005BotModeDefaultJoinLeaveRemainsCompactAuthorOnly() throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", "BOT");
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);

        ConfigManager config = commitModular(cfg, bundled("/messages.yml"), bundled("/events.yml"), bundled("/advanced.yml"));
        BotRecorder bot = connectedBot(config);
        DiscordEventNotifier notifier = new DiscordEventNotifier(bot.service(), config);

        // Returning player with default bundled player.join / player.leave
        Player alex = mockPlayer("Alex", UUID.randomUUID(), true, "world", "Alex");
        PlayerEventListener pel = new PlayerEventListener(notifier, config, null, new ChatMetadataService());
        pel.onJoin(new PlayerJoinEvent(alex, "joined"));
        pel.onQuit(new PlayerQuitEvent(alex, "quit"));

        assertEquals(2, bot.sentPayloads().size());
        MessageEmbed joinEmbed = ((net.dv8tion.jda.api.utils.messages.MessageCreateData) bot.sentPayloads().get(0))
                .getEmbeds().get(0);
        MessageEmbed leaveEmbed = ((net.dv8tion.jda.api.utils.messages.MessageCreateData) bot.sentPayloads().get(1))
                .getEmbeds().get(0);
        assertTrue(joinEmbed.getDescription() == null || joinEmbed.getDescription().isBlank(),
                "Default returning join embed should stay compact author-only");
        assertTrue(leaveEmbed.getDescription() == null || leaveEmbed.getDescription().isBlank(),
                "Default leave embed should stay compact author-only");
        assertTrue(joinEmbed.getAuthor().getName().contains("Alex joined"));
        assertTrue(leaveEmbed.getAuthor().getName().contains("Alex left"));

        // Verify empty-map fallback safety when template key absent
        String fallbackDesc = "Welcome NewPlayer to the server!";
        MessageEmbed defaultFirstJoin = DiscordEmbedFactory.playerJoined(
                "NewPlayer", fallbackDesc, true, null, null);
        assertNotNull(defaultFirstJoin);
        assertEquals(fallbackDesc, defaultFirstJoin.getDescription());
    }
}
