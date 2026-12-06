package com.minebridge;

import com.minebridge.config.ConfigManager;
import com.minebridge.discord.IntegrationMode;
import com.minebridge.discord.WebhookService;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Timeout;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MineBridgePluginWebhookLoggingTest {

    private static final String SECRET_TOKEN = "very-secret-webhook-token-xyz987";
    private static final String VALID_URL =
            "https://discord.com/api/webhooks/123456789012345678/" + SECRET_TOKEN;

    private static ConfigManager createConfig(String webhookUrl) {
        ConfigManager.WebhookSettings webhook =
                new ConfigManager.WebhookSettings(webhookUrl, "{prefix}{player}", "");
        ConfigManager.Settings settings = new ConfigManager.Settings(
                IntegrationMode.WEBHOOK,
                "", "", true, true,
                Map.of(), true, true,
                new ConfigManager.DeathSettings(false, false, false, false, false, "", "", "", 0, Map.of(), Map.of()),
                new ConfigManager.AchievementSettings(false, false, false, false, "", "", "", "", "", "", "", 0, Map.of()),
                new ConfigManager.DiscordEventsSettings(false, false, "",
                        false, "", false, false, false, false, "", Map.of(), false, false, "", false, false, false),
                webhook,
                "TestServer",
                new ConfigManager.EmbedFooterSettings("", ""));
        ConfigManager manager = new ConfigManager(null);
        manager.commit(new ConfigManager.Candidate(settings, List.of()));
        return manager;
    }

    private static Response responseFor(Request request, int code, String body) {
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Status " + code)
                .body(ResponseBody.create(body, MediaType.parse("application/json")))
                .build();
    }

    private static Call stubCall(Request request, Response response) {
        return new Call() {
            @Override public Request request() { return request; }
            @Override public Response execute() { return response; }
            @Override public void enqueue(Callback responseCallback) {}
            @Override public void cancel() {}
            @Override public boolean isExecuted() { return true; }
            @Override public boolean isCanceled() { return false; }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public Call clone() { return this; }
        };
    }

    @Test
    void productionFactoryRoutesInfoAndFailureWarningsToPluginLoggerWithoutSecrets() {
        List<LogRecord> records = new ArrayList<>();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });

        Call.Factory failingFactory = request ->
                stubCall(request, responseFor(request, 404, "{\"message\":\"Unknown Webhook " + SECRET_TOKEN + "\"}"));

        WebhookService service = MineBridgePlugin.createWebhookService(
                createConfig(VALID_URL), failingFactory, logger);

        service.start();
        String secretMessage = "Confidential player secret message";
        assertTrue(service.send("Alex", "", secretMessage));
        service.processOutgoing();
        service.stop();

        List<String> infoMessages = records.stream()
                .filter(r -> r.getLevel().equals(Level.INFO))
                .map(LogRecord::getMessage)
                .toList();
        List<String> warningMessages = records.stream()
                .filter(r -> r.getLevel().equals(Level.WARNING))
                .map(LogRecord::getMessage)
                .toList();

        assertEquals(2, infoMessages.size());
        assertTrue(infoMessages.get(0).contains("Discord Webhook integration initialized"));
        assertTrue(infoMessages.get(1).contains("Discord Webhook service stopped"));

        assertEquals(1, warningMessages.size());
        assertTrue(warningMessages.get(0).contains("HTTP 404"));
        assertFalse(warningMessages.get(0).contains(SECRET_TOKEN));
        assertFalse(warningMessages.get(0).contains(secretMessage));
        assertFalse(warningMessages.get(0).contains("https://"));

        // Invalid destination is also surfaced through the plugin logger
        records.clear();
        WebhookService invalidUrlService = MineBridgePlugin.createWebhookService(
                createConfig("https://evil.example/webhooks/" + SECRET_TOKEN), null, logger);
        assertFalse(invalidUrlService.send("Alex", "", secretMessage));
        assertTrue(records.stream().anyMatch(r ->
                r.getLevel().equals(Level.WARNING) && r.getMessage().contains("invalid or unapproved")));
        assertTrue(records.stream().noneMatch(r ->
                r.getMessage().contains(SECRET_TOKEN) || r.getMessage().contains("evil.example")));
    }
}
