package com.minebridge.lifecycle;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.ExtensionLifecycleService;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.config.ConfigManager;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.core.command.sync.SyncOutcome;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.ReloadResult;
import com.minebridge.discord.WebhookService;
import net.dv8tion.jda.api.JDA;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Timeout;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStreamReader;
import java.io.StringReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LifecycleReloadReportingTest {

    private static final String BOT_TOKEN = "synthetic-test-bot-token-12345";
    private static final String CHANNEL_ID = "123456789012345678";
    private static final String WEBHOOK_URL =
            "https://discord.com/api/webhooks/123456789012345678/mock-token";

    @TempDir
    Path tempDir;

    @Test
    void allOperatingModesReportExtensionReloadFailuresAndPreserveDiscordReload() {
        for (com.minebridge.discord.IntegrationMode from : com.minebridge.discord.IntegrationMode.values()) {
            for (com.minebridge.discord.IntegrationMode to : com.minebridge.discord.IntegrationMode.values()) {
                assertModeTransitionReportsExtensionFailure(from, to);
            }
        }
    }

    private void assertModeTransitionReportsExtensionFailure(
            com.minebridge.discord.IntegrationMode from,
            com.minebridge.discord.IntegrationMode to) {
        String label = from + " -> " + to;
        ConfigManager.Candidate initial = candidateFor(from);
        ConfigManager.Candidate next = candidateFor(to);
        ConfigManager config = new ConfigManager(null);
        config.commit(initial);

        AtomicInteger jdaFactoryCalls = new AtomicInteger();
        AtomicBoolean failExt = new AtomicBoolean(true);
        AtomicInteger goodExtReloads = new AtomicInteger();
        AtomicInteger badExtReloads = new AtomicInteger();
        List<String> warnings = new ArrayList<>();

        JDA mockJda = (JDA) Proxy.newProxyInstance(
                JDA.class.getClassLoader(),
                new Class<?>[]{JDA.class},
                (proxy, method, args) -> {
                    if ("getStatus".equals(method.getName())) {
                        return JDA.Status.CONNECTED;
                    }
                    if ("getGuilds".equals(method.getName())) {
                        return List.of();
                    }
                    return null;
                });

        CommandSubsystem subsystem = newSubsystem(() -> IntegrationMode.valueOf(config.currentSettings().mode().name()));
        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("good-ext")
                        .name("GoodExt")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 3, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override public void onExtensionEnable(MineBridgeExtensionContext ctx) {}
                    @Override public void onExtensionReload(MineBridgeExtensionContext ctx) {
                        goodExtReloads.incrementAndGet();
                    }
                    @Override public void onExtensionDisable() {}
                },
                Set.of());
        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("bad-ext")
                        .name("BadExt")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 3, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override public void onExtensionEnable(MineBridgeExtensionContext ctx) {}
                    @Override public void onExtensionReload(MineBridgeExtensionContext ctx) {
                        badExtReloads.incrementAndGet();
                        if (failExt.get()) {
                            throw new IllegalStateException("simulated reload failure");
                        }
                    }
                    @Override public void onExtensionDisable() {}
                },
                Set.of());
        subsystem.enableExtensions();

        AtomicReference<ConfigManager.Candidate> currentCandidate = new AtomicReference<>(initial);
        LifecycleManager manager = new LifecycleManager(
                config,
                currentCandidate::get,
                (com.minebridge.hook.ChatMetadataService) null,
                cfg -> new DiscordService(null, cfg, settings -> {
                    jdaFactoryCalls.incrementAndGet();
                    return mockJda;
                }, msg -> {}, msg -> {}),
                cfg -> new WebhookService(cfg, noopCallFactory(), msg -> {}, msg -> {}, null),
                Runnable::run,
                () -> {},
                () -> {},
                msg -> {},
                warnings::add,
                () -> 0L);
        manager.setCommandSubsystem(subsystem);
        manager.start();

        int callsBeforeReload = jdaFactoryCalls.get();
        currentCandidate.set(next);
        AtomicReference<ReloadResult> outcomeRef = new AtomicReference<>();
        manager.reload(outcomeRef::set);

        ReloadResult outcome = outcomeRef.get();
        assertNotNull(outcome, label + ": missing reload result");
        assertFalse(outcome.successful(), label + ": must not report total success when bad-ext failed");
        assertTrue(outcome.message().contains("bad-ext"),
                label + ": result must mention bad-ext, got: " + outcome.message());
        assertFalse(outcome.message().contains("good-ext"),
                label + ": result must not list succeeded good-ext as failed, got: " + outcome.message());
        assertEquals(1, goodExtReloads.get(), label + ": good-ext must reload once");
        assertEquals(1, badExtReloads.get(), label + ": bad-ext must reload once");

        if (to != com.minebridge.discord.IntegrationMode.WEBHOOK) {
            assertTrue(outcome.message().contains("Discord reload succeeded"),
                    label + ": result must note Discord reload succeeded, got: " + outcome.message());
            assertTrue(jdaFactoryCalls.get() >= callsBeforeReload,
                    label + ": Discord service must remain active/reloaded even when extension fails");
            assertNotNull(manager.getDiscordService(), label + ": DiscordService must still be active");
        }

        assertTrue(warnings.stream().anyMatch(w -> w.contains("bad-ext")),
                label + ": warning log must mention bad-ext");

        manager.shutdown();
    }

    @Test
    void publicExtensionLifecycleServiceEnforcesStateReloadAndRollback() {
        CommandSubsystem subsystem = newSubsystem(() -> IntegrationMode.BOT);
        AtomicBoolean shouldFail = new AtomicBoolean(false);
        AtomicInteger reloadCalls = new AtomicInteger();

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("linkedplayer")
                        .name("MineBridge LinkedPlayer")
                        .version("1.1.0")
                        .minimumApiVersion(new ApiVersion(1, 3, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override public void onExtensionEnable(MineBridgeExtensionContext ctx) {}
                    @Override public void onExtensionReload(MineBridgeExtensionContext ctx) {
                        reloadCalls.incrementAndGet();
                        if (shouldFail.get()) {
                            throw new IllegalStateException("boom");
                        }
                    }
                    @Override public void onExtensionDisable() {}
                },
                Set.of());

        ExtensionLifecycleService svc = subsystem.getApi().getExtensionLifecycleService();
        assertEquals(ExtensionLifecycleService.LifecycleState.UNKNOWN, svc.getLifecycleState("missing"));
        assertEquals(ExtensionLifecycleService.LifecycleState.NOT_ENABLED, svc.getLifecycleState("linkedplayer"));

        subsystem.enableExtensions();
        assertEquals(ExtensionLifecycleService.LifecycleState.ENABLED, svc.getLifecycleState("linkedplayer"));

        ExtensionLifecycleService.ReloadResult ok = svc.reloadExtension("linkedplayer");
        assertTrue(ok.isSuccess());
        assertEquals(ExtensionLifecycleService.ReloadStatus.SUCCESS, ok.status());
        assertEquals(1, reloadCalls.get());

        shouldFail.set(true);
        ExtensionLifecycleService.ReloadResult failed = svc.reloadExtension("linkedplayer");
        assertFalse(failed.isSuccess());
        assertEquals(ExtensionLifecycleService.ReloadStatus.FAILED, failed.status());
        assertEquals(2, reloadCalls.get());
        assertEquals(ExtensionLifecycleService.LifecycleState.ENABLED, svc.getLifecycleState("linkedplayer"));

        assertTrue(subsystem.getLifecycleController().disable("linkedplayer", false).isSuccess());
        assertEquals(ExtensionLifecycleService.LifecycleState.DISABLED, svc.getLifecycleState("linkedplayer"));
        ExtensionLifecycleService.ReloadResult disabledReload = svc.reloadExtension("linkedplayer");
        assertFalse(disabledReload.isSuccess());
        assertEquals(ExtensionLifecycleService.ReloadStatus.INVALID_STATE, disabledReload.status());
        assertEquals(2, reloadCalls.get());

        subsystem.shutdown(null);
    }

    private CommandSubsystem newSubsystem(java.util.function.Supplier<IntegrationMode> modeSupplier) {
        return new CommandSubsystem(
                "1.7.0",
                modeSupplier,
                tempDir.resolve("ext-" + System.nanoTime()),
                Logger.getLogger("ReloadReportTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, commands) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                TimeUnit.MILLISECONDS.toNanos(50),
                System::nanoTime);
    }

    private ConfigManager.Candidate candidateFor(com.minebridge.discord.IntegrationMode mode) {
        YamlConfiguration config = new YamlConfiguration();
        try {
            try (var stream = getClass().getResourceAsStream("/config.yml")) {
                if (stream != null) {
                    YamlConfiguration defaults = new YamlConfiguration();
                    defaults.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
                    config.setDefaults(defaults);
                }
            }
            String yaml = """
                    discord:
                      mode: %s
                      bot-token: "%s"
                      channel-id: "%s"
                      webhook:
                        url: "%s"
                        username: "{player}"
                    server:
                      name: "TestServer"
                    """.formatted(mode.name(), BOT_TOKEN, CHANNEL_ID, WEBHOOK_URL);
            config.load(new StringReader(yaml));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return new ConfigManager(null).candidateFrom(config, null);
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
            @Override public void enqueue(Callback responseCallback) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };
    }
}
