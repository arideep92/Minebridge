package com.minebridge.discord;

import com.minebridge.config.ConfigManager;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
<<<<<<< HEAD
=======
import okio.Buffer;
>>>>>>> origin/main
import okio.Timeout;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
<<<<<<< HEAD
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
=======
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
>>>>>>> origin/main
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebhookServiceTest {

    private static final String VALID_WEBHOOK_URL =
            "https://discord.com/api/webhooks/123456789012345678/test-secret-token_ABC123";
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json");

    private ConfigManager createConfig(String webhookUrl, String serverName) {
        ConfigManager.WebhookSettings webhook =
                new ConfigManager.WebhookSettings(webhookUrl, "{player}", "https://avatar.invalid");
        ConfigManager.EmbedFooterSettings footer =
                new ConfigManager.EmbedFooterSettings("MineBridge | {server}", "https://footer.icon");
        ConfigManager.Settings settings = new ConfigManager.Settings(
                IntegrationMode.WEBHOOK,
                "", "", true, true,
                Map.of(), true, true,
                new ConfigManager.DeathSettings(false, false, false, false, false, "", "", "", 0, Map.of(), Map.of()),
                new ConfigManager.AchievementSettings(false, false, false, false, "", "", "", "", "", "", "", 0, Map.of()),
                new ConfigManager.DiscordEventsSettings(true, true, "MineBridge | Minecraft Events",
                        true, "", true, true, true, false, "", Map.of(), false, false, "", false, false, false),
                webhook,
                serverName,
                footer);
        ConfigManager manager = new ConfigManager(null);
        manager.commit(new ConfigManager.Candidate(settings, List.of()));
        return manager;
    }

    private static Response createResponse(Request request, int code, String body, Map<String, String> headers) {
        Response.Builder builder = new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(code == 200 || code == 204 ? "OK" : "Status " + code);
        if (headers != null) {
            headers.forEach(builder::addHeader);
        }
        if (body != null) {
            builder.body(ResponseBody.create(body, JSON_MEDIA));
        } else {
            builder.body(ResponseBody.create("", JSON_MEDIA));
        }
        return builder.build();
    }

    static class StubCall implements Call {
        private final Request request;
        private final Response response;
        private final IOException exception;
        private boolean executed;

        public StubCall(Request request, Response response) {
            this.request = request;
            this.response = response;
            this.exception = null;
        }

        public StubCall(Request request, IOException exception) {
            this.request = request;
            this.response = null;
            this.exception = exception;
        }

        @Override
        public Request request() {
            return request;
        }

        @Override
        public Response execute() throws IOException {
            if (executed) {
                throw new IllegalStateException("Already executed");
            }
            executed = true;
            if (exception != null) {
                throw exception;
            }
            return response;
        }

        @Override
        public void enqueue(Callback responseCallback) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void cancel() {
        }

        @Override
        public boolean isExecuted() {
            return executed;
        }

        @Override
        public boolean isCanceled() {
            return false;
        }

        @Override
        public Timeout timeout() {
            return Timeout.NONE;
        }

        @Override
        public Call clone() {
            return this;
        }
    }

    @Test
    void serializesPlainTextPayloadCorrectly() {
        String json = WebhookService.buildPayload(
                "Hello world!",
                "Alex",
                "https://example.com/avatar.png",
                List.of(),
                "Survival",
                null);

        DataObject root = DataObject.fromJson(json);

        assertEquals("Hello world!", root.getString("content"));
        assertEquals("Alex", root.getString("username"));
        assertEquals("https://example.com/avatar.png", root.getString("avatar_url"));
        assertFalse(root.hasKey("embeds"));
    }

    @Test
    void serializesRichEmbedPayloadCorrectly() {
        MessageEmbed embed = DiscordEmbedFactory.playerJoined(
                "Alex",
                "Alex joined the server.",
                false,
                "MineBridge | {server}");

        ConfigManager.EmbedFooterSettings footerSettings =
                new ConfigManager.EmbedFooterSettings("MineBridge | {server}", "https://icon.invalid");

        String json = WebhookService.buildPayload(
                null,
                "ServerBot",
                null,
                List.of(embed),
                "SMP",
                footerSettings);

        DataObject root = DataObject.fromJson(json);

        assertEquals("ServerBot", root.getString("username"));
        assertTrue(root.hasKey("embeds"));
        DataArray embeds = root.getArray("embeds");
        assertEquals(1, embeds.length());

        DataObject embedNode = embeds.getObject(0);
<<<<<<< HEAD
        assertEquals("PLAYER JOINED", embedNode.getString("title"));
        assertEquals("Alex joined the server.", embedNode.getString("description"));
        assertEquals(DiscordEmbedFactory.JOIN_COLOR, embedNode.getInt("color"));
=======
        assertFalse(embedNode.hasKey("title"));
        assertEquals("Alex joined the server", embedNode.getObject("author").getString("name"));
        assertEquals("https://mc-heads.net/avatar/Alex/64", embedNode.getObject("author").getString("icon_url"));
        assertEquals(DiscordEmbedFactory.JOIN_COLOR, embedNode.getInt("color"));
        assertFalse(embedNode.hasKey("fields"));
        assertFalse(embedNode.hasKey("timestamp"));
>>>>>>> origin/main

        DataObject footer = embedNode.getObject("footer");
        assertEquals("MineBridge | SMP", footer.getString("text"));
        assertEquals("https://icon.invalid", footer.getString("icon_url"));
<<<<<<< HEAD

        DataArray fields = embedNode.getArray("fields");
        assertEquals(2, fields.length());
        DataObject field1 = fields.getObject(0);
        assertEquals("Player", field1.getString("name"));
        assertEquals("Alex", field1.getString("value"));
        assertTrue(field1.getBoolean("inline"));

        DataObject field2 = fields.getObject(1);
        assertEquals("Status", field2.getString("name"));
        assertEquals("Online", field2.getString("value"));
=======
    }

    @Test
    void verifiesDefaultWebhookEmbedPayloadHasNoFooterAndNoTimestamp() {
        MessageEmbed embed = DiscordEmbedFactory.playerJoined(
                "Alex",
                "Alex joined the server.",
                false,
                null);

        String json = WebhookService.buildPayload(
                null,
                "ServerBot",
                null,
                List.of(embed),
                "SMP",
                new ConfigManager.EmbedFooterSettings("", ""));

        DataObject root = DataObject.fromJson(json);
        DataObject embedNode = root.getArray("embeds").getObject(0);

        assertFalse(embedNode.hasKey("timestamp"), "Webhook embed payload must not have timestamp");
        assertFalse(embedNode.hasKey("footer"), "Webhook embed payload must not have default footer");
>>>>>>> origin/main
    }

    @Test
    void replacesServerPlaceholderInUsernameAndFooter() {
        MessageEmbed embed = DiscordEmbedFactory.base(
                "Title", "Desc", 0x123456, "Footer: {server}", null).build();
        String json = WebhookService.buildPayload(
                "Test",
                "{server} Relay",
                null,
                List.of(embed),
                "SurvivalWorld",
                null);

        DataObject root = DataObject.fromJson(json);

        assertEquals("SurvivalWorld Relay", root.getString("username"));
        DataObject embedNode = root.getArray("embeds").getObject(0);
        assertEquals("Footer: SurvivalWorld", embedNode.getObject("footer").getString("text"));
    }

    @Test
    void rejectsInvalidOrUnapprovedWebhookUrls() {
        List<String> warnings = new ArrayList<>();
        ConfigManager config = createConfig("https://unapproved-host.com/api/webhooks/123/token", "Server");
        WebhookService service = new WebhookService(config, null, warnings::add);

        boolean sent = service.send("Alex", "", "Hello!");

        assertFalse(sent);
        assertEquals(1, service.getOutgoingDropped());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("invalid or unapproved")));
        assertTrue(warnings.stream().noneMatch(w -> w.contains("unapproved-host.com")));
    }

    @Test
    void queueOverflowIncrementsOutgoingDropped() {
        List<String> warnings = new ArrayList<>();
        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, null, warnings::add);

        // Capacity is 100
        for (int i = 0; i < 100; i++) {
            assertTrue(service.send("Alex", "", "Message " + i));
        }
        assertEquals(100, service.getQueueSize());
        assertEquals(0, service.getOutgoingDropped());

        // 101st message should overflow
        assertFalse(service.send("Alex", "", "Overflow message"));
        assertEquals(1, service.getOutgoingDropped());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("queue is full")));
    }

    @Test
    void dispatchesSuccessfulHttpResponse() {
        AtomicInteger executedCount = new AtomicInteger(0);
        Call.Factory callFactory = request -> {
            executedCount.incrementAndGet();
            return new StubCall(request, createResponse(request, 204, null, Map.of()));
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, callFactory, null, null);

        assertTrue(service.send("Alex", "", "Test message"));
        assertEquals(1, service.getQueueSize());

        service.processOutgoing();

        assertEquals(1, executedCount.get());
        assertEquals(0, service.getQueueSize());
        assertEquals(0, service.getOutgoingDropped());
        assertEquals("READY", service.getState());
    }

    @Test
    void handlesHttp429AndParsesRetryAfterHeaderAndBody() {
        assertEquals(1500L, WebhookService.parseRetryAfterMs(
                createResponse(new Request.Builder().url(VALID_WEBHOOK_URL).build(),
                        429, "", Map.of("Retry-After", "1.5")), ""));

        assertEquals(2500L, WebhookService.parseRetryAfterMs(
                createResponse(new Request.Builder().url(VALID_WEBHOOK_URL).build(),
                        429, "", Map.of()), "{\"retry_after\": 2.5}"));

        List<String> warnings = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger(0);
        Call.Factory callFactory = request -> {
            int attempt = callCount.incrementAndGet();
            if (attempt == 1) {
                return new StubCall(request, createResponse(request, 429, "{\"retry_after\": 0.05}", Map.of()));
            }
            return new StubCall(request, createResponse(request, 204, null, Map.of()));
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, callFactory, null, warnings::add);

        service.send("Alex", "", "Rate-limited message");

        // Attempt 1 -> 429
        service.processOutgoing();
        assertEquals(1, callCount.get());
        assertEquals(0, service.getOutgoingDropped()); // not dropped yet, queued for retry!

        // Immediate retry is rate-limited
        service.processOutgoing();
        assertEquals(1, callCount.get()); // did not attempt send because rate limit window is active

        // Wait for rate limit window (50ms)
        try {
            Thread.sleep(60);
        } catch (InterruptedException ignored) {
        }

        // Attempt 2 -> 204 Success
        service.processOutgoing();
        assertEquals(2, callCount.get());
        assertEquals(0, service.getQueueSize());
        assertEquals(0, service.getOutgoingDropped());
    }

    @Test
    void handlesHttp400BadRequestWithoutRetrying() {
        List<String> warnings = new ArrayList<>();
        Call.Factory callFactory = request ->
                new StubCall(request, createResponse(request, 400, "Bad Request", Map.of()));

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, callFactory, null, warnings::add);

        service.send("Alex", "", "Malformed content");
        service.processOutgoing();

        assertEquals(1, service.getOutgoingDropped());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("HTTP 400 Bad Request")));
    }

    @Test
    void handlesHttp401And404InvalidWebhookWithoutRetrying() {
        List<String> warnings = new ArrayList<>();
        Call.Factory callFactory = request ->
                new StubCall(request, createResponse(request, 404, "Not Found", Map.of()));

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, callFactory, null, warnings::add);

        service.send("Alex", "", "Content");
        service.processOutgoing();

        assertEquals(1, service.getOutgoingDropped());
        assertEquals("INVALID_WEBHOOK", service.getState());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("HTTP 404")));
    }

    @Test
    void handlesHttp5xxWithControlledRetries() {
        List<String> warnings = new ArrayList<>();
        AtomicInteger callCount = new AtomicInteger(0);
        Call.Factory callFactory = request -> {
            callCount.incrementAndGet();
            return new StubCall(request, createResponse(request, 500, "Internal Server Error", Map.of()));
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, callFactory, null, warnings::add);

        service.send("Alex", "", "Content");

        // Attempt 1 -> 500
        service.processOutgoing();
        assertEquals(1, callCount.get());
        assertEquals(0, service.getOutgoingDropped()); // scheduled for retry

        assertTrue(warnings.stream().anyMatch(w -> w.contains("HTTP 500")));
    }

    @Test
    void secretTokensAreNeverLogged() {
        List<String> warnings = new ArrayList<>();
        List<String> infos = new ArrayList<>();
        Call.Factory callFactory = request ->
                new StubCall(request, createResponse(request, 401, "Invalid token", Map.of()));

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, callFactory, infos::add, warnings::add);

        service.send("Alex", "", "Message with secret");
        service.processOutgoing();

        List<String> allLogs = new ArrayList<>(warnings);
        allLogs.addAll(infos);

        for (String log : allLogs) {
            assertFalse(log.contains("test-secret-token_ABC123"),
                    "Log contained unmasked secret token: " + log);
        }
    }

    @Test
<<<<<<< HEAD
=======
    void testSanitizeWebhookUsername() {
        assertEquals("Minecraft", WebhookService.sanitizeWebhookUsername(null));
        assertEquals("Minecraft", WebhookService.sanitizeWebhookUsername("   "));
        assertEquals("Player", WebhookService.sanitizeWebhookUsername("clyde"));
        assertEquals("Player", WebhookService.sanitizeWebhookUsername("CLYDE"));
        assertEquals("Player", WebhookService.sanitizeWebhookUsername("Clyde"));
        assertEquals("Steve @\u200Beveryone", WebhookService.sanitizeWebhookUsername("Steve @everyone"));
        assertEquals("Steve @\u200Bhere", WebhookService.sanitizeWebhookUsername("Steve @here"));

        String longName = "A".repeat(100);
        String sanitized = WebhookService.sanitizeWebhookUsername(longName);
        assertEquals(80, sanitized.length());
    }

    @Test
    void testSanitizeAvatarUrl() {
        assertEquals("", WebhookService.sanitizeAvatarUrl(null));
        assertEquals("", WebhookService.sanitizeAvatarUrl(""));
        assertEquals("", WebhookService.sanitizeAvatarUrl("none"));
        assertEquals("", WebhookService.sanitizeAvatarUrl("disabled"));
        assertEquals("", WebhookService.sanitizeAvatarUrl("ftp://invalid.com/icon.png"));
        assertEquals("https://example.com/avatar.png",
                WebhookService.sanitizeAvatarUrl("https://example.com/avatar.png"));
    }

    @Test
    void testLongMessageSplittingInSend() {
        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, null, null, null);

        String longMsg = "A".repeat(3500);
        assertTrue(service.send("Alex", "", longMsg));
        // 3500 chars should be split into 2 segments enqueued
        assertEquals(2, service.getQueueSize());
    }

    @Test
>>>>>>> origin/main
    void shutdownClosesQueueAndReleasesResources() {
        List<String> infos = new ArrayList<>();
        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Server");
        WebhookService service = new WebhookService(config, null, infos::add, null);

        service.start();
        assertEquals("READY", service.getState());

        service.stop();
        assertEquals("STOPPED", service.getState());
        assertTrue(service.isStopping());
        assertFalse(service.send("Alex", "", "Message after stop"));
        assertEquals(1, service.getOutgoingDropped());
        assertTrue(infos.stream().anyMatch(i -> i.contains("service stopped")));
    }

    @Test
<<<<<<< HEAD
    void shutdownCancelsInflightCallWithoutWaitingForWorker() throws InterruptedException {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch cancelSignal = new CountDownLatch(1);
        AtomicBoolean canceled = new AtomicBoolean();
        Call.Factory callFactory = request -> new Call() {
            private volatile boolean executed;

            @Override
            public Request request() {
                return request;
            }

            @Override
            public Response execute() throws IOException {
                executed = true;
                requestStarted.countDown();
                boolean interrupted = false;
                while (cancelSignal.getCount() > 0) {
                    try {
                        cancelSignal.await();
                    } catch (InterruptedException exception) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return createResponse(request, 204, null, Map.of());
            }

            @Override
            public void enqueue(Callback responseCallback) {
                throw new UnsupportedOperationException();
=======
    void shutdownDrainsAlreadyQueuedMessagesAndRepeatedShutdownIsIdempotent() {
        List<String> executedPayloads = new ArrayList<>();
        List<String> infos = new ArrayList<>();
        Call.Factory callFactory = request -> new StubCall(
                request, createResponse(request, 204, null, Map.of())) {
            @Override
            public Response execute() throws IOException {
                Buffer buffer = new Buffer();
                if (request.body() != null) {
                    request.body().writeTo(buffer);
                }
                executedPayloads.add(buffer.readUtf8());
                return super.execute();
            }
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, callFactory, infos::add, null);
        service.start();

        assertTrue(service.send("Alex", "https://example.com/a.png", "Queued one"));
        assertTrue(service.send("Steve", "https://example.com/b.png", "Queued two"));
        assertTrue(service.sendEmbed("Survival", "",
                DiscordEmbedFactory.serverStopped("Survival", "")));
        assertEquals(3, service.getQueueSize());

        service.stop();
        assertEquals(3, executedPayloads.size(),
                "stop() must drain all already-accepted messages before closing the queue");
        assertEquals(0, service.getQueueSize());
        assertEquals(0, service.getOutgoingDropped());
        assertEquals("STOPPED", service.getState());
        assertTrue(service.isStopping());

        // Repeated stop() calls must remain safe no-ops without duplicate logs or requests
        service.stop();
        assertEquals(3, executedPayloads.size());
        long stoppedLogCount = infos.stream().filter(i -> i.contains("service stopped")).count();
        assertEquals(1L, stoppedLogCount);

        // Post-shutdown sends must still be rejected
        assertFalse(service.send("Alex", "", "After stop"));
        assertEquals(1, service.getOutgoingDropped());
    }

    @Test
    void shutdownDrainBoundedWhenRateLimitedDoesNotHang() {
        Call.Factory callFactory = request ->
                new StubCall(request, createResponse(request, 429, "{\"retry_after\": 60.0}", Map.of()));
        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, callFactory, null, null);
        service.start();

        assertTrue(service.send("Alex", "", "First"));
        assertTrue(service.send("Alex", "", "Second"));

        long startNanos = System.nanoTime();
        service.stop();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(elapsedMs < 1000L, "Shutdown drain must not sleep on rate-limit backoff: " + elapsedMs + "ms");
        assertEquals(0, service.getQueueSize());
        assertEquals(2, service.getOutgoingDropped());
        assertEquals("STOPPED", service.getState());
    }

    @Test
    void buildPayloadAndEndToEndSendIncludeAllowedMentionsProtection() throws IOException {
        // 1. Direct buildPayload plain text with mentions, normal text, and Markdown
        String rawText = "Hello **team** *friend*! @everyone @here <@123456789012345678> <@&987654321098765432>";
        String plainJson = WebhookService.buildPayload(
                rawText,
                "Alex",
                "https://example.com/alex.png",
                List.of(),
                "Survival",
                null);
        DataObject plainRoot = DataObject.fromJson(plainJson);
        assertEquals("Alex", plainRoot.getString("username"));
        assertEquals("https://example.com/alex.png", plainRoot.getString("avatar_url"));
        assertEquals(rawText, plainRoot.getString("content"));
        assertTrue(plainRoot.hasKey("allowed_mentions"));
        assertEquals(0, plainRoot.getObject("allowed_mentions").getArray("parse").length());

        // 2. Direct buildPayload embed with mention-like text inside description
        MessageEmbed embed = DiscordEmbedFactory.death(
                "",
                "Alex was killed near <@123456789012345678> and @everyone",
                new com.minebridge.death.DeathContext("Alex", "", "lava", com.minebridge.death.DeathCategory.LAVA, null),
                DiscordEmbedFactory.DEATH_COLOR,
                "");
        String embedJson = WebhookService.buildPayload(
                null,
                "Survival",
                "",
                List.of(embed),
                "Survival",
                new ConfigManager.EmbedFooterSettings("", ""));
        DataObject embedRoot = DataObject.fromJson(embedJson);
        assertTrue(embedRoot.hasKey("allowed_mentions"));
        assertEquals(0, embedRoot.getObject("allowed_mentions").getArray("parse").length());
        assertTrue(embedRoot.hasKey("embeds"));

        // 3. End-to-end RelayMessageFormatter -> WebhookService.send -> serialized HTTP body
        List<String> sentJsonPayloads = new ArrayList<>();
        Call.Factory captureFactory = request -> new StubCall(
                request, createResponse(request, 204, null, Map.of())) {
            @Override
            public Response execute() throws IOException {
                Buffer buffer = new Buffer();
                if (request.body() != null) {
                    request.body().writeTo(buffer);
                }
                sentJsonPayloads.add(buffer.readUtf8());
                return super.execute();
            }
        };
        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, captureFactory, null, null);
        String formatted = RelayMessageFormatter.formatForDiscord(
                "{message}",
                "Alex",
                "Alex",
                "&b&lHello&r **world**! Ping @everyone @here <@123456789012345678> <@&987654321098765432>",
                "",
                "Survival",
                "",
                "",
                "world",
                "world",
                "",
                MinecraftToDiscordFormatter.Options.DEFAULT);
        assertTrue(service.send("Alex", "https://example.com/alex.png", formatted));
        service.processOutgoing();

        assertEquals(1, sentJsonPayloads.size());
        DataObject wireRoot = DataObject.fromJson(sentJsonPayloads.get(0));
        assertTrue(wireRoot.hasKey("allowed_mentions"));
        assertEquals(0, wireRoot.getObject("allowed_mentions").getArray("parse").length());
        String wireContent = wireRoot.getString("content");
        assertTrue(wireContent.contains("**Hello**"), "Minecraft formatting must be preserved");
        assertTrue(wireContent.contains("\\*\\*world\\*\\*"), "Escaped markdown syntax must remain intact");
        assertFalse(wireContent.contains("@everyone"), "Raw @everyone must remain escaped");
        assertFalse(wireContent.contains("@here"), "Raw @here must remain escaped");
    }

    @Test
    void stalledShutdownHttpRequestIsCancelledWithinSingleDeadline() {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch executeStarted = new CountDownLatch(1);
        CountDownLatch cancelLatch = new CountDownLatch(1);

        Call.Factory stallingFactory = request -> new StubCall(
                request, createResponse(request, 204, null, Map.of())) {
            @Override
            public Response execute() throws IOException {
                executeStarted.countDown();
                try {
                    cancelLatch.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("Call cancelled");
>>>>>>> origin/main
            }

            @Override
            public void cancel() {
<<<<<<< HEAD
                canceled.set(true);
                cancelSignal.countDown();
            }

            @Override
            public boolean isExecuted() {
                return executed;
            }

            @Override
            public boolean isCanceled() {
                return canceled.get();
            }

            @Override
            public Timeout timeout() {
                return Timeout.NONE;
            }

            @Override
            public Call clone() {
                throw new UnsupportedOperationException();
            }
        };
        WebhookService service = new WebhookService(
                createConfig(VALID_WEBHOOK_URL, "Server"), callFactory, null, null);
        service.start();
        assertTrue(service.send("Alex", "", "Message"));
        assertTrue(requestStarted.await(2, TimeUnit.SECONDS));

        long stopStarted = System.nanoTime();
        try {
            service.stop();
            long stopDurationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted);

            assertTrue(stopDurationMillis < 1_500, "stop() blocked for " + stopDurationMillis + "ms");
            assertTrue(canceled.get());
        } finally {
            cancelSignal.countDown();
            service.stop();
        }
=======
                cancelled.set(true);
                cancelLatch.countDown();
            }
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, stallingFactory, null, null);
        service.start();

        assertTrue(service.send("Alex", "", "Stalled message"));
        assertTrue(service.send("Alex", "", "Queued behind stalled"));

        long startNanos = System.nanoTime();
        service.stop();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(cancelled.get(), "Active stalled HTTP Call must be cancelled when shutdown deadline expires");
        assertTrue(elapsedMs >= 1300L && elapsedMs < 2500L,
                "Shutdown must finish within ~1500ms deadline, actual: " + elapsedMs + "ms");
        assertEquals(0, service.getQueueSize());
        assertEquals(2, service.getOutgoingDropped());
        assertEquals("STOPPED", service.getState());
    }

    @Test
    void stalledWorkerHttpRequestDuringStopTerminatesWithinSingleDeadline() throws InterruptedException {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch workerInCall = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);

        Call.Factory blockingWorkerFactory = request -> new StubCall(
                request, createResponse(request, 204, null, Map.of())) {
            @Override
            public Response execute() throws IOException {
                workerInCall.countDown();
                try {
                    releaseWorker.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("Worker call cancelled");
            }

            @Override
            public void cancel() {
                cancelled.set(true);
                releaseWorker.countDown();
            }
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, blockingWorkerFactory, null, null);
        service.start();

        assertTrue(service.send("Alex", "", "Worker in-flight"));
        assertTrue(service.send("Alex", "", "Remaining in queue"));
        assertTrue(workerInCall.await(3, TimeUnit.SECONDS), "Periodic worker should pick up queued item");

        long startNanos = System.nanoTime();
        service.stop();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(cancelled.get(), "In-flight periodic worker Call must be cancelled at deadline");
        assertTrue(elapsedMs < 2500L,
                "Total stop() across worker await + drain must share 1.5s budget, actual: " + elapsedMs + "ms");
        assertEquals(0, service.getQueueSize());
        assertEquals(2, service.getOutgoingDropped());
        assertEquals("STOPPED", service.getState());
    }

    @Test
    void shutdownDiscardsActiveBackoffRetryAndStillDrainsQueuedMessages() throws InterruptedException {
        AtomicInteger callIndex = new AtomicInteger(0);
        List<String> succeededPayloads = new ArrayList<>();
        Call.Factory factory = request -> {
            int attempt = callIndex.incrementAndGet();
            if (attempt == 1) {
                return new StubCall(request, createResponse(request, 500, "Server Error", Map.of()));
            }
            return new StubCall(request, createResponse(request, 204, null, Map.of())) {
                @Override
                public Response execute() throws IOException {
                    Buffer buffer = new Buffer();
                    if (request.body() != null) {
                        request.body().writeTo(buffer);
                    }
                    succeededPayloads.add(buffer.readUtf8());
                    return super.execute();
                }
            };
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, factory, null, null);

        assertTrue(service.send("Alex", "", "Fails with 500"));
        service.processOutgoing(); // schedules pendingRetry with 500ms backoff
        assertTrue(service.send("Survival", "", "Server is offline"));

        long startNanos = System.nanoTime();
        service.stop();
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(elapsedMs < 1000L, "Shutdown must not sleep on retry backoff: " + elapsedMs + "ms");
        assertEquals(1, service.getOutgoingDropped(), "Active backoff pendingRetry should be dropped");
        assertEquals(1, succeededPayloads.size(), "Remaining queued message should still drain");
        assertTrue(succeededPayloads.get(0).contains("Server is offline"));
        assertEquals("STOPPED", service.getState());
    }

    @Test
    void concurrentSendAndStopAccountingIsAtomicAndSafe() throws InterruptedException {
        AtomicInteger httpDelivered = new AtomicInteger(0);
        Call.Factory factory = request -> new StubCall(
                request, createResponse(request, 204, null, Map.of())) {
            @Override
            public Response execute() throws IOException {
                httpDelivered.incrementAndGet();
                return super.execute();
            }
        };

        ConfigManager config = createConfig(VALID_WEBHOOK_URL, "Survival");
        WebhookService service = new WebhookService(config, factory, null, null);
        service.start();

        int producerCount = 4;
        int perProducer = 20;
        ExecutorService pool = Executors.newFixedThreadPool(producerCount);
        CountDownLatch ready = new CountDownLatch(producerCount);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(producerCount);
        AtomicInteger acceptedCount = new AtomicInteger(0);
        AtomicInteger rejectedCount = new AtomicInteger(0);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        for (int p = 0; p < producerCount; p++) {
            final int pid = p;
            pool.execute(() -> {
                ready.countDown();
                try {
                    go.await();
                    for (int m = 0; m < perProducer; m++) {
                        if (service.send("Player" + pid, "", "msg-" + pid + "-" + m)) {
                            acceptedCount.incrementAndGet();
                        } else {
                            rejectedCount.incrementAndGet();
                        }
                    }
                } catch (Throwable t) {
                    failures.add(t);
                } finally {
                    done.countDown();
                }
            });
        }

        try {
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            go.countDown();
            service.stop();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertTrue(failures.isEmpty(), "Concurrent send/stop threw: " + failures);
        assertTrue(service.isStopping());
        assertEquals("STOPPED", service.getState());
        assertEquals(0, service.getQueueSize());
        assertEquals(producerCount * perProducer, acceptedCount.get() + rejectedCount.get());
        assertEquals(acceptedCount.get() + rejectedCount.get(),
                httpDelivered.get() + service.getOutgoingDropped(),
                "Every sent message must be either delivered or accounted in outgoingDropped");
>>>>>>> origin/main
    }
}
