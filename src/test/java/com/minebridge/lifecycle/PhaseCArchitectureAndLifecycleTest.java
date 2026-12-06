package com.minebridge.lifecycle;

import com.minebridge.command.MineBridgeCommand;
import com.minebridge.command.MineBridgeStatus;
import com.minebridge.config.ConfigManager;
import com.minebridge.discord.DiscordEmbedFactory;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.IntegrationMode;
import com.minebridge.discord.MinecraftToDiscordFormatter;
import com.minebridge.discord.RelayMessageFormatter;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.SkinAvatarService;
import com.minebridge.discord.WebhookService;
import com.minebridge.hook.ChatMetadataService;
import com.minebridge.hook.LuckPermsHook;
import net.dv8tion.jda.api.JDA;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Timeout;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhaseCArchitectureAndLifecycleTest {

    private static final String BOT_TOKEN = "synthetic-test-bot-token-12345";
    private static final String CHANNEL_ID = "123456789012345678";
    private static final String WEBHOOK_URL =
            "https://discord.com/api/webhooks/123456789012345678/test-webhook-token";

    private static YamlConfiguration bundled(String resource) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        try (var stream = PhaseCArchitectureAndLifecycleTest.class.getResourceAsStream(resource)) {
            assertNotNull(stream);
            yaml.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return yaml;
    }

    private static ConfigManager.Candidate modularCandidate(
            String mode, boolean luckPermsEnabled) throws Exception {
        YamlConfiguration cfg = bundled("/config.yml");
        cfg.set("discord.mode", mode);
        cfg.set("discord.bot-token", BOT_TOKEN);
        cfg.set("discord.channel-id", CHANNEL_ID);
        cfg.set("discord.webhook.url", WEBHOOK_URL);

        YamlConfiguration adv = bundled("/advanced.yml");
        adv.set("integrations.luckperms.enabled", luckPermsEnabled);

        ConfigManager manager = new ConfigManager(null);
        ConfigManager.Candidate candidate = manager.candidateFromModular(
                cfg, bundled("/messages.yml"), bundled("/events.yml"), adv, null);
        assertTrue(candidate.valid(), candidate.errors().toString());
        return candidate;
    }

    private static Call.Factory noopCallFactory() {
        return request -> new Call() {
            @Override public Request request() { return request; }
            @Override public Response execute() {
                return new Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(204)
                        .message("No Content")
                        .body(ResponseBody.create("", MediaType.get("application/json")))
                        .build();
            }
            @Override public void enqueue(Callback cb) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };
    }

    private static JDA connectedJda() {
        return (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(),
                new Class<?>[]{JDA.class},
                (proxy, method, args) -> "getStatus".equals(method.getName()) ? JDA.Status.CONNECTED : null);
    }

    @Test
    void lifecycleManagerReflectsLuckPermsToggleAcrossReloadWithoutStaleHook() throws Exception {
        ConfigManager configManager = new ConfigManager(null);
        ConfigManager.Candidate initiallyDisabled = modularCandidate("WEBHOOK", false);
        ConfigManager.Candidate laterEnabled = modularCandidate("WEBHOOK", true);
        AtomicReference<ConfigManager.Candidate> nextCandidate = new AtomicReference<>(initiallyDisabled);

        AtomicBoolean pluginPresent = new AtomicBoolean(true);
        LuckPermsHook liveLuckPerms = new LuckPermsHook(pluginPresent::get, (p, u) -> "[Admin] ");
        ChatMetadataService metadataService = new ChatMetadataService(
                liveLuckPerms, null, null, null, null, msg -> {}, configManager::integrations);

        LifecycleManager lifecycle = new LifecycleManager(
                configManager,
                nextCandidate::get,
                metadataService,
                cfg -> new DiscordService(null, cfg, ignored -> connectedJda(), m -> {}, m -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), m -> {}, m -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                m -> {},
                m -> {},
                () -> 1000L);

        lifecycle.start();
        assertFalse(lifecycle.getStatus().luckPermsAvailable(),
                "LuckPerms disabled in advanced.yml must report Unavailable initially");

        // Enable LuckPerms in config and reload
        nextCandidate.set(laterEnabled);
        AtomicReference<ReloadResult> reloadRes = new AtomicReference<>();
        lifecycle.reload(reloadRes::set);
        assertNotNull(reloadRes.get());
        assertTrue(reloadRes.get().successful());

        assertTrue(lifecycle.getStatus().luckPermsAvailable(),
                "Reloading with integrations.luckperms.enabled=true must report Available dynamically");
        assertNotNull(lifecycle.getLuckPermsHook());
        lifecycle.shutdown();
    }

    @Test
    void lifecycleManagerHandlesAllNineModeTransitionsCleanly() throws Exception {
        ConfigManager configManager = new ConfigManager(null);
        AtomicReference<ConfigManager.Candidate> candidateRef =
                new AtomicReference<>(modularCandidate("BOT", true));

        LifecycleManager lifecycle = new LifecycleManager(
                configManager,
                candidateRef::get,
                new ChatMetadataService(null, null, null, null, null, m -> {}, configManager::integrations),
                cfg -> new DiscordService(null, cfg, ignored -> connectedJda(), m -> {}, m -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), m -> {}, m -> {}),
                Runnable::run,
                () -> {},
                () -> {},
                m -> {},
                m -> {},
                () -> 500L);

        lifecycle.start();
        assertEquals(IntegrationMode.BOT, lifecycle.getStatus().mode());

        List<String> targetModes = List.of(
                "BOT",
                "WEBHOOK",
                "WEBHOOK",
                "HYBRID",
                "HYBRID",
                "BOT",
                "HYBRID",
                "WEBHOOK",
                "BOT");
        for (String targetMode : targetModes) {
            candidateRef.set(modularCandidate(targetMode, true));
            AtomicReference<ReloadResult> resultRef = new AtomicReference<>();
            lifecycle.reload(resultRef::set);
            assertNotNull(resultRef.get(), "Expected reload callback for transition to " + targetMode);
            assertTrue(resultRef.get().successful(), "Reload to " + targetMode + " failed: " + resultRef.get().message());

            MineBridgeStatus status = lifecycle.getStatus();
            assertEquals(IntegrationMode.valueOf(targetMode), status.mode());
            assertNotNull(lifecycle.getEventNotifier());
            assertNotNull(lifecycle.getChatListener());
            if ("WEBHOOK".equals(targetMode)) {
                assertTrue(lifecycle.getDiscordService() == null);
                assertNotNull(lifecycle.getWebhookService());
            } else if ("BOT".equals(targetMode)) {
                assertNotNull(lifecycle.getDiscordService());
                assertTrue(lifecycle.getWebhookService() == null);
            } else {
                assertNotNull(lifecycle.getDiscordService());
                assertNotNull(lifecycle.getWebhookService());
            }
        }
        lifecycle.shutdown();
    }

    @Test
    void webhookServiceStopClearsSkinAvatarCache() throws Exception {
        ConfigManager configManager = new ConfigManager(null);
        configManager.commit(modularCandidate("WEBHOOK", true));
        WebhookService webhook = new WebhookService(configManager, noopCallFactory(), m -> {}, m -> {});
        webhook.start();

        String resolved = webhook.resolvePlayerAvatarUrl(UUID.randomUUID());
        assertTrue(resolved.contains("crafatar.com/avatars/"));
        assertEquals(1, webhook.getSkinAvatarService().getCacheSize());

        webhook.stop();
        assertEquals(0, webhook.getSkinAvatarService().getCacheSize(),
                "WebhookService.stop() must clear retained SkinAvatarService entries");
    }

    @Test
    void consolidatedHelpersPreserveFormattingValidationAndFooterInvariants() {
        // 1. Default footer normalization & player avatar sanitization
        assertTrue(DiscordEmbedFactory.isDefaultFooter(null));
        assertTrue(DiscordEmbedFactory.isDefaultFooter(""));
        assertTrue(DiscordEmbedFactory.isDefaultFooter("   "));
        assertTrue(DiscordEmbedFactory.isDefaultFooter("MineBridge | Minecraft Events"));
        assertFalse(DiscordEmbedFactory.isDefaultFooter("Custom Survival Footer"));

        assertEquals("https://mc-heads.net/avatar/Steve_1/64", DiscordEmbedFactory.playerAvatarUrl("Steve_1!@#"));
        assertEquals("https://mc-heads.net/avatar/Steve/64", DiscordEmbedFactory.playerAvatarUrl("!!!"));

        // 2. RelayMessageFormatter affix spacing & lonely surrogate stripping
        assertEquals("\\[VIP\\] Steve: hi @\u200Beveryone",
                RelayMessageFormatter.formatForDiscord(
                        "{prefix}{player}{suffix}: {message}",
                        "Steve", "Steve", "hi @everyone", "", "SMP", "&6[VIP]", "", "", "", "",
                        MinecraftToDiscordFormatter.Options.DEFAULT));
        assertEquals("Steve \\[\\*\\]: hi",
                RelayMessageFormatter.formatForDiscord(
                        "{prefix}{player} {suffix}: {message}",
                        "Steve", "Steve", "hi", "", "SMP", "", "&7[*]", "", "", "",
                        MinecraftToDiscordFormatter.Options.DEFAULT));
        assertEquals("ab", RelayMessageFormatter.sanitizeText("a\uD800\u0007b"));
        assertEquals("[VIP] Steve",
                RelayMessageFormatter.formatWebhookUsername("{prefix}{player} {suffix}", "Steve", "SMP", "&a[VIP]"));

        // 3. SkinAvatarService cache TTL and bounded capacity
        SkinAvatarService cache = new SkinAvatarService(TimeUnit.MINUTES.toNanos(5), 2);
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        UUID u3 = UUID.randomUUID();
        String url1 = cache.getAvatarUrl(u1, "P1", "https://example.com/{uuid}.png", "S");
        assertTrue(url1.contains(u1.toString()));
        assertEquals(
                "https://other/" + u1 + ".png",
                cache.getAvatarUrl(u1, "P1", "https://other/{uuid}.png", "S"));
        cache.getPlayerAvatar(u2, "fallback");
        cache.getPlayerAvatar(u3, "fallback");
        assertTrue(cache.getCacheSize() <= 2);
        assertEquals("fallback", cache.getPlayerAvatar(null, "fallback"));

        // 4. ConfigManager shared ConfigValidator behavior across modes
        List<String> hybridErrors = ConfigManager.validateConfiguration(
                IntegrationMode.HYBRID, "invalid token", "bad", true, ConfigManager.defaultWebhookSettings());
        assertEquals(3, hybridErrors.size());
        assertEquals("https://discord.com/api/webhooks/123456789012345678/********",
                ConfigManager.maskWebhookUrl(WEBHOOK_URL));

        Map<String, String> okDeaths = Map.of("other", "&c{victim}");
        assertFalse(ConfigManager.validateDeathMessageTemplates(okDeaths).isEmpty());
    }

    @Test
    void mineBridgeCommandFailsSafelyWhenDegradedWithoutConfigOrServer() {
        List<String> messages = new ArrayList<>();
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(
                CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "sendMessage" -> {
                            if (args != null && args.length > 0 && args[0] instanceof String s) {
                                messages.add(s);
                            }
                            return null;
                        }
                        case "hasPermission" -> {
                            return true;
                        }
                        default -> {
                            return null;
                        }
                    }
                });
        Command dummyCmd = new Command("minebridge") {
            @Override
            public boolean execute(CommandSender commandSender, String s, String[] strings) {
                return false;
            }
        };

        MineBridgeCommand command = new MineBridgeCommand(null, null);
        assertTrue(command.onCommand(sender, dummyCmd, "mb", new String[]{"help"}));
        assertTrue(command.onCommand(sender, dummyCmd, "mb", new String[]{"status"}));
        assertTrue(command.onCommand(sender, dummyCmd, "mb", new String[]{"server"}));
        assertTrue(command.onCommand(sender, dummyCmd, "mb", new String[]{"players"}));
        assertTrue(command.onCommand(sender, dummyCmd, "mb", new String[]{"reload"}));
        assertEquals(List.of("help", "status", "reload"), command.onTabComplete(sender, dummyCmd, "mb", new String[]{""}));
        assertFalse(messages.isEmpty());
    }
}
