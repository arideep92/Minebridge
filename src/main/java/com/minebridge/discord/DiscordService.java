package com.minebridge.discord;

import com.minebridge.MineBridgePlugin;
import com.minebridge.command.MineBridgeStatus;
import com.minebridge.config.ConfigManager;
import com.minebridge.core.command.CommandSubsystem;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.requests.CloseCode;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.plugin.IllegalPluginAccessException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;

public final class DiscordService {

    static final long DEFAULT_SHUTDOWN_EMBED_TIMEOUT_MS = 1500L;
    private static final int OUTGOING_QUEUE_CAPACITY = 100;
    private static final long DIAGNOSTIC_INTERVAL_NANOS = 30_000_000_000L;
    private static final long CONNECTION_TIMEOUT_NANOS = 45_000_000_000L;

    private final MineBridgePlugin plugin;
    private final ConfigManager config;
    private final BlockingMessageQueue outgoingQueue =
            new BlockingMessageQueue(OUTGOING_QUEUE_CAPACITY);
    private final AtomicLong outgoingDropped = new AtomicLong();
    private final Object lifecycleLock = new Object();
    private final ReloadRequestGate reloadRequests = new ReloadRequestGate();
    private final ActiveClientSnapshot<JDA> incomingClient = new ActiveClientSnapshot<>();
    private final OutboundSendGate<JDA> outboundSendGate = new OutboundSendGate<>();
    private final InboundMessageProcessor<InboundMessageProcessor.ChatMessage> inboundProcessor;
    private final RateLimitedDiagnostics diagnostics =
            new RateLimitedDiagnostics(DIAGNOSTIC_INTERVAL_NANOS);
    private final Function<ConfigManager.Settings, JDA> clientFactory;
    private final Consumer<String> infoLogger;
    private final Consumer<String> warningLogger;
    private final Consumer<String> inboundBroadcaster;

    private volatile JDA jda;
    private volatile JDA pendingJda;
    private volatile CommandSubsystem commandSubsystem;
    private volatile BukkitTask presenceUpdateTask;
    private volatile boolean stopping;
    private volatile String lastConnectionState = "NOT_STARTED";
    private boolean starting;
    private long connectionDeadlineNanos;
    private boolean connectionFailureReported;
    private boolean hasConnected;
    private boolean latestReloadInProgress;
    private ConfigManager.Settings pendingSettings;
    private long pendingRequestId;
    private Consumer<ReloadResult> startupCallback;
    private Consumer<ReloadResult> pendingReload;

    public DiscordService(MineBridgePlugin plugin, ConfigManager config) {
        this(
                plugin,
                config,
                null,
                message -> {
                    if (plugin != null) {
                        plugin.getLogger().info(message);
                    }
                },
                message -> {
                    if (plugin != null) {
                        plugin.getLogger().warning(message);
                    }
                });
    }

    public DiscordService(
            MineBridgePlugin plugin,
            ConfigManager config,
            Function<ConfigManager.Settings, JDA> clientFactory,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger) {
        this(plugin, config, clientFactory, infoLogger, warningLogger, null);
    }

    DiscordService(
            MineBridgePlugin plugin,
            ConfigManager config,
            Function<ConfigManager.Settings, JDA> clientFactory,
            Consumer<String> infoLogger,
            Consumer<String> warningLogger,
            Consumer<String> inboundBroadcaster) {
        this.plugin = plugin;
        this.config = config;
        this.clientFactory = clientFactory != null ? clientFactory : this::createClient;
        this.infoLogger = infoLogger != null ? infoLogger : ignored -> { };
        this.warningLogger = warningLogger != null ? warningLogger : ignored -> { };
        this.inboundBroadcaster = inboundBroadcaster;
        this.inboundProcessor = new InboundMessageProcessor<>(
                InboundMessageProcessor.DEFAULT_CAPACITY,
                InboundMessageProcessor.DEFAULT_BATCH_SIZE,
                new InboundRateLimiter(
                        InboundMessageProcessor.DEFAULT_PER_USER_BURST,
                        InboundMessageProcessor.DEFAULT_PER_USER_REFILL_NANOS,
                        InboundMessageProcessor.DEFAULT_GLOBAL_BURST,
                        InboundMessageProcessor.DEFAULT_GLOBAL_REFILL_NANOS,
                        System::nanoTime),
                task -> {
                    if (inboundBroadcaster != null) {
                        task.run();
                        return true;
                    }
                    if (plugin == null) {
                        return false;
                    }
                    try {
                        plugin.getServer().getScheduler().runTask(plugin, task);
                        return true;
                    } catch (IllegalPluginAccessException exception) {
                        return false;
                    }
                },
                this::broadcastIncoming);
    }

    public void setCommandSubsystem(CommandSubsystem commandSubsystem) {
        this.commandSubsystem = commandSubsystem;
    }

    public boolean start() {
        return start(null);
    }

    public void markConfigurationInvalid() {
        synchronized (lifecycleLock) {
            if (jda == null) {
                lastConnectionState = "INVALID_CONFIGURATION";
            }
        }
    }

    public long beginReloadRequest() {
        synchronized (lifecycleLock) {
            long requestId = reloadRequests.nextRequest();
            latestReloadInProgress = true;
            if (jda == null) {
                lastConnectionState = "CONNECTING";
            }
            return requestId;
        }
    }

    public void finishReloadRequest(long requestId, String failureState) {
        synchronized (lifecycleLock) {
            if (!reloadRequests.isCurrent(requestId)) {
                return;
            }
            latestReloadInProgress = false;
            if (jda == null && pendingJda == null && !stopping) {
                lastConnectionState = failureState;
            }
        }
    }

    public boolean start(Consumer<ReloadResult> callback) {
        ConfigManager.Settings settings = config != null ? config.currentSettings() : null;
        List<String> errors = ConfigManager.validateConfiguration(settings);
        if (!errors.isEmpty()) {
            reportConfigurationErrors(errors);
            complete(callback, new ReloadResult(false, String.join(" ", errors)));
            return false;
        }

        ReloadResult immediateResult = null;
        boolean startClient = false;
        boolean startAccepted = true;
        synchronized (lifecycleLock) {
            if (stopping) {
                immediateResult = new ReloadResult(false, "MineBridge is shutting down.");
                startAccepted = false;
            } else if (jda != null) {
                if (callback != null) {
                    if (jda.getStatus() == JDA.Status.CONNECTED) {
                        immediateResult = new ReloadResult(
                                true, "Discord is already connected.");
                    } else {
                        startupCallback = callback;
                        setConnectionDeadline();
                    }
                }
            } else if (starting) {
                immediateResult = new ReloadResult(
                        false, "Discord startup is already in progress.");
            } else {
                starting = true;
                lastConnectionState = "CONNECTING";
                hasConnected = false;
                setConnectionDeadline();
                startClient = true;
            }
        }
        if (!startClient) {
            complete(callback, immediateResult);
            return startAccepted;
        }

        JDA created;
        try {
            created = clientFactory.apply(settings);
        } catch (IllegalArgumentException exception) {
            return startupFailed(
                    callback,
                    "Discord rejected the configured token or client settings. "
                            + "Verify the token and enabled gateway intents; no token was logged.");
        } catch (RuntimeException exception) {
            return startupFailed(
                    callback,
                    "Discord client startup failed (" + exception.getClass().getSimpleName()
                            + "). Check network access and bot configuration; no token was logged.");
        }

        boolean staleStartup;
        synchronized (lifecycleLock) {
            starting = false;
            staleStartup = stopping || jda != null;
            if (!staleStartup) {
                jda = created;
                incomingClient.activate(created, settings);
                startupCallback = callback;
            }
        }
        if (staleStartup) {
            created.shutdownNow();
            complete(callback, new ReloadResult(false, stopping
                    ? "MineBridge is shutting down."
                    : "Discord startup was superseded by another client."));
            return false;
        }
        infoLogger.accept(
                "Discord client started; waiting for the gateway connection.");
        if (created.getStatus() == JDA.Status.CONNECTED) {
            onGatewayReady(created);
        }
        return true;
    }

    public void reload(
            long requestId,
            ConfigManager.Candidate candidate,
            Consumer<ReloadResult> callback) {
        if (!candidate.valid()) {
            finishReloadRequest(requestId, "INVALID_CONFIGURATION");
            complete(callback, new ReloadResult(
                    false, String.join(" ", candidate.errors())));
            return;
        }

        JDA previousPending = null;
        Consumer<ReloadResult> superseded = null;
        boolean requestStale;
        synchronized (lifecycleLock) {
            requestStale = stopping || !reloadRequests.isCurrent(requestId);
            if (!requestStale) {
                previousPending = pendingJda;
                superseded = pendingReload;
                pendingJda = null;
                pendingSettings = null;
                pendingReload = null;
            }
        }
        if (previousPending != null) {
            previousPending.shutdownNow();
        }
        complete(superseded, new ReloadResult(false, "A newer reload replaced this request."));
        if (requestStale) {
            complete(callback, new ReloadResult(false,
                    "This reload was superseded or MineBridge is shutting down."));
            return;
        }

        JDA created;
        try {
            created = clientFactory.apply(candidate.settings());
        } catch (IllegalArgumentException exception) {
            finishReloadRequest(requestId, "FAILED");
            complete(callback, new ReloadResult(false,
                    "Discord rejected the candidate configuration. Verify the token "
                            + "and gateway intents; no token was logged."));
            return;
        } catch (RuntimeException exception) {
            finishReloadRequest(requestId, "FAILED");
            complete(callback, new ReloadResult(false,
                    "Could not start the replacement Discord client ("
                            + exception.getClass().getSimpleName()
                            + "). The previous connection and configuration remain active."));
            return;
        }

        boolean staleAfterCreate;
        synchronized (lifecycleLock) {
            staleAfterCreate = stopping || !reloadRequests.isCurrent(requestId);
            if (!staleAfterCreate) {
                pendingJda = created;
                pendingSettings = candidate.settings();
                pendingRequestId = requestId;
                pendingReload = callback;
                if (jda == null) {
                    lastConnectionState = "CONNECTING";
                }
                connectionDeadlineNanos =
                        System.nanoTime() + CONNECTION_TIMEOUT_NANOS;
            }
        }
        if (staleAfterCreate) {
            created.shutdownNow();
            finishReloadRequest(requestId, "DISCONNECTED");
            complete(callback, new ReloadResult(false,
                    "This reload was superseded or MineBridge is shutting down."));
            return;
        }
        infoLogger.accept(
                "Replacement Discord client started; waiting for the gateway connection.");
        if (created.getStatus() == JDA.Status.CONNECTED) {
            onGatewayReady(created);
        }
    }

    public MineBridgeStatus getStatus(long uptimeMillis) {
        synchronized (lifecycleLock) {
            JDA current = jda;
            String state = current == null
                    ? lastConnectionState : current.getStatus().name();
            String channelId = config != null ? config.getChannelId() : "";
            boolean channelAvailable = current != null
                    && current.getStatus() == JDA.Status.CONNECTED
                    && channelId != null
                    && !channelId.isBlank()
                    && current.getTextChannelById(channelId) != null;
            return new MineBridgeStatus(
                    IntegrationMode.BOT,
                    state,
                    channelAvailable,
                    outgoingQueue.size(),
                    outgoingQueue.capacity(),
                    uptimeMillis,
                    config != null && config.chatEnabled(),
                    config != null && config.eventsEnabled(),
                    outgoingDropped.get(),
                    false);
        }
    }

    public long getOutgoingDropped() {
        return outgoingDropped.get();
    }

    static String stateAfterPendingDiscard(
            String activeState, String newerPendingState, String fallbackState) {
        if (newerPendingState != null) {
            return newerPendingState;
        }
        if (activeState != null) {
            return activeState;
        }
        return "CONNECTING".equals(fallbackState) ? "DISCONNECTED" : fallbackState;
    }

    public void send(String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        if (!RelayMessageFormatter.isWithinDiscordLimit(message)) {
            warnRateLimited(
                    "outgoing-too-long",
                    "An outgoing message exceeded Discord's 2000-character limit and was dropped.");
            return;
        }
        if (!outgoingQueue.offer(message)) {
            outgoingDropped.incrementAndGet();
            warnRateLimited(
                    "outgoing-dropped",
                    "The outgoing Discord queue is full or closed; a new message was dropped.");
        }
    }

    public void sendEventEmbed(String channelId, MessageEmbed embed) {
        if (embed == null) {
            return;
        }
        MessageCreateData message = DiscordEmbedFactory.createMessageData(embed);
        sendNotificationRequest(channelId, channel -> channel.sendMessage(message)
                .queue(
                        ignored -> { },
                        error -> warnRateLimited(
                                "embed-api-rejected",
                                formatFailureDiagnostic(
                                        "Discord rejected an announcement embed", error))));
    }

    public void sendPlainMessage(String channelId, String message) {
        if (message == null || message.isBlank()) {
            return;
        }
        if (!RelayMessageFormatter.isWithinDiscordLimit(message)) {
            warnRateLimited(
                    "outgoing-too-long",
                    "An outgoing message exceeded Discord's 2000-character limit and was dropped.");
            return;
        }
        sendNotificationRequest(channelId, channel -> channel.sendMessage(message)
                .setAllowedMentions(List.of())
                .queue(
                        ignored -> { },
                        error -> warnRateLimited(
                                "outgoing-api-rejected",
                                formatFailureDiagnostic(
                                        "Discord rejected an announcement message", error))));
    }

    public void sendEventEmbedSync(String channelId, MessageEmbed embed, long timeoutMillis) {
        if (embed == null) {
            return;
        }
        MessageCreateData message = DiscordEmbedFactory.createMessageData(embed);
        sendNotificationRequest(channelId, channel -> {
            CompletableFuture<Void> completed = new CompletableFuture<>();
            channel.sendMessage(message).queue(
                    ignored -> completed.complete(null),
                    error -> {
                        warnRateLimited(
                                "embed-api-rejected",
                                formatFailureDiagnostic(
                                        "Discord rejected an announcement embed", error));
                        completed.completeExceptionally(error);
                    });
            try {
                completed.get(Math.max(1L, timeoutMillis), TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (TimeoutException exception) {
                warnRateLimited(
                        "embed-api-timeout",
                        "Timed out waiting to deliver Discord announcement embed during shutdown.");
            } catch (ExecutionException ignored) {
                // Already logged by queue error callback.
            }
        });
    }

    private void sendNotificationRequest(
            String channelId,
            java.util.function.Consumer<TextChannel> sendRequest) {
        sendNotificationRequest(
                channelId,
                sendRequest,
                "announcement-discord-unavailable",
                "An announcement was skipped because Discord is not connected.",
                "announcement-channel-unavailable",
                "An announcement was skipped because its Discord channel is unavailable.",
                "announcement-submit-failed",
                "Could not submit an announcement to Discord.");
    }

    private void sendNotificationRequest(
            String channelId,
            java.util.function.Consumer<TextChannel> sendRequest,
            String disconnectedCategory,
            String disconnectedMessage,
            String channelCategory,
            String channelMessage,
            String submitCategory,
            String submitMessage) {
        JDA current = jda;
        if (stopping || current == null || current.getStatus() != JDA.Status.CONNECTED) {
            warnRateLimited(disconnectedCategory, disconnectedMessage);
            return;
        }
        TextChannel channel = channelId == null || channelId.isBlank()
                ? null : current.getTextChannelById(channelId);
        if (channel == null) {
            warnRateLimited(channelCategory, channelMessage);
            return;
        }
        submitSafely(
                () -> sendRequest.accept(channel),
                failure -> warnRateLimited(
                        submitCategory,
                        formatFailureDiagnostic(submitMessage, failure)));
    }

    static boolean submitSafely(
            Runnable submission,
            java.util.function.Consumer<RuntimeException> onFailure) {
        try {
            submission.run();
            return true;
        } catch (RuntimeException exception) {
            onFailure.accept(exception);
            return false;
        }
    }

    public void processOutgoing() {
        checkConnectionHealth();
        if (stopping) {
            return;
        }

        JDA current;
        TextChannel channel;
        String message;
        long sendId;
        synchronized (lifecycleLock) {
            if (stopping) {
                return;
            }
            current = jda;
            if (current == null || current.getStatus() != JDA.Status.CONNECTED) {
                return;
            }

            String channelId = config != null ? config.getChannelId() : "";
            channel = channelId == null || channelId.isBlank()
                    ? null : current.getTextChannelById(channelId);
            if (channel == null) {
                warnRateLimited(
                        "channel-unavailable",
                        "The configured Discord channel is unavailable in JDA's cache; queued messages are retained.");
                return;
            }

            sendId = outboundSendGate.tryBegin(current);
            if (sendId == 0) {
                return;
            }
            message = outgoingQueue.poll();
            if (message == null) {
                outboundSendGate.finish(sendId);
                return;
            }
        }

        try {
            channel.sendMessage(message)
                    .setAllowedMentions(List.of())
                    .queue(
                            ignored -> finishSend(sendId),
                            error -> {
                                warnRateLimited(
                                        "outgoing-api-rejected",
                                        formatFailureDiagnostic(
                                                "Discord rejected an outgoing message; it was dropped",
                                                error));
                                finishSend(sendId);
                            });
        } catch (RuntimeException exception) {
            warnRateLimited(
                    "outgoing-submit-failed",
                    formatFailureDiagnostic(
                            "Could not submit an outgoing message to Discord; it was dropped",
                            exception));
            finishSend(sendId);
        }
    }

    public boolean isConnected() {
        JDA current = jda;
        return current != null && current.getStatus() == JDA.Status.CONNECTED;
    }

    public boolean isStopping() {
        return stopping;
    }

    public ConfigManager.Settings captureIncomingSettings(JDA source) {
        return incomingClient.capture(source);
    }

    public void receiveIncoming(
            String userId, InboundMessageProcessor.ChatMessage message) {
        if (stopping) {
            return;
        }
        InboundMessageProcessor.SubmissionResult result =
                inboundProcessor.submit(userId, message);
        if (result == InboundMessageProcessor.SubmissionResult.QUEUE_FULL) {
            warnRateLimited(
                    "inbound-dropped",
                    "The inbound Discord queue is full; a new message was dropped.");
        } else if (result == InboundMessageProcessor.SubmissionResult.SCHEDULER_UNAVAILABLE) {
            warnRateLimited(
                    "inbound-scheduler-unavailable",
                    "Could not schedule inbound Discord messages; the inbound queue was closed.");
        }
    }

    public void stop() {
        JDA previous;
        JDA previousPending;
        JDA retiring;
        Consumer<ReloadResult> pending;
        Consumer<ReloadResult> starting;
        synchronized (lifecycleLock) {
            stopping = true;
            this.starting = false;
            previous = jda;
            previousPending = pendingJda;
            jda = null;
            pendingJda = null;
            pendingSettings = null;
            reloadRequests.nextRequest();
            latestReloadInProgress = false;
            incomingClient.clear();
            pending = pendingReload;
            pendingReload = null;
            starting = startupCallback;
            startupCallback = null;
            lastConnectionState = "SHUTDOWN";
            retiring = outboundSendGate.close();
            inboundProcessor.close();
        }
        outgoingQueue.close();
        if (previous != null) {
            previous.shutdownNow();
        }
        if (previousPending != null) {
            previousPending.shutdownNow();
        }
        if (retiring != null) {
            retiring.shutdownNow();
        }
        cancelPresenceRefresh();
        complete(pending, new ReloadResult(false, "MineBridge shut down before Discord connected."));
        complete(starting, new ReloadResult(false, "MineBridge shut down before Discord connected."));
    }

    public void onGatewayReady(JDA source) {
        if (source == null) {
            return;
        }
        Consumer<ReloadResult> callback;
        Consumer<ReloadResult> replacedStartupCallback = null;
        JDA previous = null;
        JDA previousToShutdown = null;
        JDA discarded = null;
        boolean stalePending = false;
        synchronized (lifecycleLock) {
            if (stopping) {
                return;
            }
            if (source == pendingJda) {
                ConfigManager.Settings activatedSettings = pendingSettings;
                previous = jda;
                boolean activated = reloadRequests.runIfCurrent(pendingRequestId, () -> {
                    if (config != null) {
                        config.commit(new ConfigManager.Candidate(activatedSettings, List.of()));
                    }
                    jda = source;
                    incomingClient.activate(source, activatedSettings);
                });
                if (!activated) {
                    discarded = pendingJda;
                    pendingJda = null;
                    pendingSettings = null;
                    latestReloadInProgress = false;
                    callback = pendingReload;
                    pendingReload = null;
                    stalePending = true;
                } else {
                    pendingJda = null;
                    pendingSettings = null;
                    latestReloadInProgress = false;
                    if (previous != null) {
                        previousToShutdown = outboundSendGate.clientReplaced(previous);
                    }
                    lastConnectionState = "CONNECTED";
                    hasConnected = true;
                    connectionFailureReported = false;
                    callback = pendingReload;
                    pendingReload = null;
                    replacedStartupCallback = startupCallback;
                    startupCallback = null;
                }
            } else if (source == jda) {
                lastConnectionState = "CONNECTED";
                hasConnected = true;
                connectionFailureReported = false;
                callback = startupCallback;
                startupCallback = null;
            } else {
                return;
            }
        }
        if (discarded != null) {
            discarded.shutdownNow();
        }
        if (!stalePending && previousToShutdown != null) {
            previousToShutdown.shutdownNow();
        }
        if (stalePending) {
            complete(callback, new ReloadResult(false,
                    "A newer reload request superseded this candidate."));
            return;
        }
        startPresenceRefresh(source);
        CommandSubsystem subsystem = commandSubsystem;
        if (subsystem != null) {
            subsystem.onJdaReady(source);
        }
        infoLogger.accept("Discord gateway connected.");
        ReloadResult result = new ReloadResult(true, "Discord connection established.");
        complete(callback, result);
        complete(replacedStartupCallback, result);
    }

    public void onGatewayDisconnect(JDA source) {
        onGatewayDisconnect(source, null, false);
    }

    public void onGatewayDisconnect(JDA source, CloseCode closeCode, boolean closedByServer) {
        if (source != null && (source == jda || source == pendingJda)) {
            warnRateLimited(
                    "gateway-disconnected",
                    formatGatewayDisconnectDiagnostic(closeCode, closedByServer));
        }
    }

    public void onGatewayResume(JDA source) {
        if (source != null && source == jda) {
            lastConnectionState = "CONNECTED";
            hasConnected = true;
            infoLogger.accept("Discord gateway session resumed.");
        }
    }

    public void onGatewaySessionInvalidate(JDA source) {
        if (source != null && (source == jda || source == pendingJda)) {
            warnRateLimited(
                    "gateway-invalidated",
                    "Discord gateway session was invalidated; JDA will start a fresh session.");
        }
    }

    public void onGatewaySessionRecreate(JDA source) {
        if (source != null && source == jda) {
            lastConnectionState = "CONNECTED";
            hasConnected = true;
            infoLogger.accept("Discord gateway session recreated.");
        }
    }

    public void onGatewayShutdown(JDA source, CloseCode closeCode, int code) {
        if (!stopping && source != null && (source == jda || source == pendingJda)) {
            warnRateLimited(
                    "gateway-shutdown",
                    formatGatewayShutdownDiagnostic(closeCode, code));
        }
    }

    public void onGatewayException(JDA source, Throwable cause) {
        if (source != null && (source == jda || source == pendingJda)) {
            warnRateLimited(
                    "gateway-exception",
                    formatFailureDiagnostic(
                            "Discord gateway encountered an unexpected exception", cause));
        }
    }

    static String formatFailureDiagnostic(String baseMessage, Throwable error) {
        return DiscordDiagnosticFormatter.formatFailureDiagnostic(baseMessage, error);
    }

    static String formatGatewayDisconnectDiagnostic(CloseCode closeCode, boolean closedByServer) {
        return DiscordDiagnosticFormatter.formatGatewayDisconnectDiagnostic(closeCode, closedByServer);
    }

    static String formatGatewayShutdownDiagnostic(CloseCode closeCode, int code) {
        return DiscordDiagnosticFormatter.formatGatewayShutdownDiagnostic(closeCode, code);
    }

    private void checkConnectionHealth() {
        Consumer<ReloadResult> callback = null;
        String message = null;
        JDA failedPending = null;
        synchronized (lifecycleLock) {
            if (stopping) {
                return;
            }
            JDA current = pendingJda != null ? pendingJda : jda;
            boolean checkingReplacement = pendingJda != null;
            if (current == null || (connectionFailureReported && !checkingReplacement)) {
                return;
            }

            boolean staleCandidate = checkingReplacement
                    && !reloadRequests.isCurrent(pendingRequestId);
            if (staleCandidate) {
                failedPending = pendingJda;
                pendingJda = null;
                pendingSettings = null;
                callback = pendingReload;
                pendingReload = null;
                JDA active = jda;
                String activeState = active == null ? null : active.getStatus().name();
                String newerPendingState = latestReloadInProgress ? "CONNECTING" : null;
                lastConnectionState = stateAfterPendingDiscard(
                        activeState, newerPendingState, lastConnectionState);
                message = "A newer reload request superseded this candidate.";
            }

            if (!staleCandidate) {
                JDA.Status status = current.getStatus();
                if (status == JDA.Status.FAILED_TO_LOGIN) {
                    message = "Discord login failed. Verify the bot token and required gateway intents.";
                } else if (status == JDA.Status.SHUTDOWN
                        || status == JDA.Status.SHUTTING_DOWN) {
                    message = "Discord client shut down before the connection became ready. "
                            + "Check the server log for gateway and network errors.";
                } else if ((checkingReplacement || !hasConnected)
                        && System.nanoTime() >= connectionDeadlineNanos
                        && status != JDA.Status.CONNECTED) {
                    message = "Discord connection was not established within 45 seconds "
                            + "(current state: " + status.name() + "). Check network access, "
                            + "bot token, and gateway intents.";
                }

                if (message != null) {
                    if (checkingReplacement) {
                        failedPending = pendingJda;
                        pendingJda = null;
                        pendingSettings = null;
                        latestReloadInProgress = false;
                        if (jda == null) {
                            lastConnectionState = status == JDA.Status.FAILED_TO_LOGIN
                                    ? "FAILED_TO_LOGIN" : status.name();
                        }
                    } else {
                        lastConnectionState = status == JDA.Status.FAILED_TO_LOGIN
                                ? "FAILED_TO_LOGIN" : status.name();
                        connectionFailureReported = true;
                    }
                    callback = checkingReplacement ? pendingReload : startupCallback;
                    if (checkingReplacement) {
                        latestReloadInProgress = false;
                    }
                    if (checkingReplacement) {
                        pendingReload = null;
                    } else {
                        startupCallback = null;
                    }
                }
            }
        }

        if (message != null) {
            if (failedPending != null) {
                failedPending.shutdownNow();
            }
            warnRateLimited("connection-failure", message);
            complete(callback, new ReloadResult(false, message));
        }
    }

    private JDA createClient(ConfigManager.Settings settings) {
        ConfigManager.BotPresenceSettings presence = settings.botPresence();
        JDABuilder builder = JDABuilder.createDefault(settings.botToken())
                .enableIntents(
                        GatewayIntent.GUILD_MESSAGES,
                        GatewayIntent.MESSAGE_CONTENT,
                        GatewayIntent.GUILD_MODERATION)
                .setMemberCachePolicy(MemberCachePolicy.NONE)
                .setStatus(toOnlineStatus(presence.status()))
                .addEventListeners(
                        new DiscordMessageListener(this),
                        new DiscordGatewayListener(this));
        CommandSubsystem subsystem = commandSubsystem;
        if (subsystem != null) {
            builder.addEventListeners(
                    subsystem.getInteractionListener(),
                    subsystem.getRecoveryListener(),
                    subsystem.getGuildEventHub());
        }
        Activity activity = createActivity(presence, settings.serverName(), 0, 0);
        if (activity != null) {
            builder.setActivity(activity);
        }
        return builder.build();
    }

    static String resolvePresenceText(
            String template, String serverName, int onlinePlayers, int maxPlayers) {
        String text = template == null ? "" : template;
        return text.replace("%online%", Integer.toString(Math.max(0, onlinePlayers)))
                .replace("%max%", Integer.toString(Math.max(0, maxPlayers)))
                .replace("%server%", serverName == null ? "" : serverName);
    }

    static OnlineStatus toOnlineStatus(String status) {
        return switch (status == null ? "" : status.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "idle" -> OnlineStatus.IDLE;
            case "dnd" -> OnlineStatus.DO_NOT_DISTURB;
            case "invisible" -> OnlineStatus.INVISIBLE;
            case "offline" -> OnlineStatus.OFFLINE;
            default -> OnlineStatus.ONLINE;
        };
    }

    static Activity createActivity(
            ConfigManager.BotPresenceSettings settings,
            String serverName,
            int onlinePlayers,
            int maxPlayers) {
        if (settings == null || "none".equals(settings.activity())) {
            return null;
        }
        String text = resolvePresenceText(
                settings.text(), serverName, onlinePlayers, maxPlayers).trim();
        if (text.isBlank()) {
            return null;
        }
        if (text.length() > 128) {
            text = text.substring(0, 128);
        }
        return switch (settings.activity()) {
            case "watching" -> Activity.watching(text);
            case "listening" -> Activity.listening(text);
            case "competing" -> Activity.competing(text);
            case "streaming" -> Activity.streaming(text, settings.streamUrl());
            default -> Activity.playing(text);
        };
    }

    private void startPresenceRefresh(JDA source) {
        cancelPresenceRefresh();
        if (plugin == null || plugin.getServer() == null || plugin.getServer().getScheduler() == null) {
            return;
        }
        ConfigManager.Settings settings = config != null ? config.currentSettings() : null;
        if (settings == null || !hasDynamicPlayerCount(settings.botPresence().text())) {
            return;
        }
        try {
            presenceUpdateTask = plugin.getServer().getScheduler().runTaskTimer(
                    plugin, () -> refreshPresence(source), 1L, 20L * 60L);
        } catch (IllegalPluginAccessException exception) {
            warningLogger.accept("Could not schedule dynamic Discord bot presence updates: "
                    + exception.getMessage());
        }
    }

    private static boolean hasDynamicPlayerCount(String text) {
        return text != null
                && (text.contains("%online%") || text.contains("%max%"));
    }

    private void refreshPresence(JDA source) {
        if (stopping || source != jda || source.getStatus() != JDA.Status.CONNECTED) {
            return;
        }
        ConfigManager.Settings settings = config != null ? config.currentSettings() : null;
        if (settings == null) {
            return;
        }
        int onlinePlayers = plugin.getServer().getOnlinePlayers().size();
        int maxPlayers = plugin.getServer().getMaxPlayers();
        ConfigManager.BotPresenceSettings presence = settings.botPresence();
        source.getPresence().setStatus(toOnlineStatus(presence.status()));
        source.getPresence().setActivity(createActivity(
                presence, settings.serverName(), onlinePlayers, maxPlayers));
    }

    private void cancelPresenceRefresh() {
        BukkitTask task = presenceUpdateTask;
        presenceUpdateTask = null;
        if (task != null) {
            task.cancel();
        }
    }

    private boolean startupFailed(Consumer<ReloadResult> callback, String message) {
        synchronized (lifecycleLock) {
            starting = false;
            if (!stopping && jda == null && pendingJda == null) {
                lastConnectionState = "FAILED";
                connectionFailureReported = true;
            }
        }
        warnRateLimited("connection-failure", message);
        complete(callback, new ReloadResult(false, message));
        return false;
    }

    private void reportConfigurationErrors(List<String> errors) {
        synchronized (lifecycleLock) {
            if (jda == null) {
                lastConnectionState = "INVALID_CONFIGURATION";
            }
        }
        for (String error : errors) {
            warnRateLimited("configuration-" + errors.indexOf(error), error);
        }
    }

    private void setConnectionDeadline() {
        connectionDeadlineNanos = System.nanoTime() + CONNECTION_TIMEOUT_NANOS;
        connectionFailureReported = false;
    }

    private void complete(Consumer<ReloadResult> callback, ReloadResult result) {
        if (callback != null) {
            callback.accept(result);
        }
    }

    private void finishSend(long sendId) {
        JDA retired = outboundSendGate.finish(sendId);
        if (retired != null) {
            retired.shutdownNow();
        }
    }

    private void broadcastIncoming(InboundMessageProcessor.ChatMessage message) {
        if (inboundBroadcaster == null && (plugin == null || !plugin.isEnabled())) {
            return;
        }
        try {
            ConfigManager.DiscordChatFormattingSettings discordFormatting =
                    config != null && config.currentSettings() != null && config.currentSettings().chatFormatting() != null
                            ? config.currentSettings().chatFormatting().discordToMinecraft()
                            : ConfigManager.defaultDiscordChatFormattingSettings();

            String formatted = RelayMessageFormatter.formatForMinecraft(
                    config != null ? config.color(message.template()) : message.template(),
                    message.player(),
                    message.displayName(),
                    message.username(),
                    message.nickname(),
                    message.content(),
                    message.timestamp(),
                    config != null && config.currentSettings() != null ? config.currentSettings().serverName() : "",
                    "",
                    "",
                    message.channel(),
                    discordFormatting.toOptions());
            if (inboundBroadcaster != null) {
                inboundBroadcaster.accept(formatted);
            } else if (plugin != null && plugin.isEnabled()) {
                plugin.getServer().broadcastMessage(formatted);
            }
        } catch (RuntimeException exception) {
            warnRateLimited(
                    "inbound-broadcast-failed",
                    formatFailureDiagnostic("Failed to broadcast an inbound Discord message", exception));
        }
    }

    private void warnRateLimited(String category, String message) {
        if (diagnostics.shouldEmit(category)) {
            warningLogger.accept(message);
        }
    }
}
