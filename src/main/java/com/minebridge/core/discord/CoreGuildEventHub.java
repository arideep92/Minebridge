package com.minebridge.core.discord;

import com.minebridge.api.discord.DiscordGuildBanEvent;
import com.minebridge.api.discord.DiscordGuildEventRegistrar;
import com.minebridge.api.discord.DiscordGuildUnbanEvent;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import net.dv8tion.jda.api.events.guild.GuildBanEvent;
import net.dv8tion.jda.api.events.guild.GuildUnbanEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Receives JDA guild ban/unban events, deduplicates gateway replays, and dispatches
 * them asynchronously to enabled extensions without blocking JDA or Bukkit main threads.
 */
public final class CoreGuildEventHub extends ListenerAdapter {
    private static final int DEDUP_CACHE_SIZE = 512;
    private static final long DEDUP_WINDOW_MILLIS = 5_000L;

    private final Executor dispatchExecutor;
    private final Function<String, ExtensionDispatchGate> gateLookup;
    private final Logger logger;
    private final Map<String, CopyOnWriteArrayList<Consumer<DiscordGuildBanEvent>>> banListeners =
            new LinkedHashMap<>();
    private final Map<String, CopyOnWriteArrayList<Consumer<DiscordGuildUnbanEvent>>> unbanListeners =
            new LinkedHashMap<>();
    private final Map<String, List<Consumer<DiscordGuildBanEvent>>> stagedBanSnapshots =
            new LinkedHashMap<>();
    private final Map<String, List<Consumer<DiscordGuildUnbanEvent>>> stagedUnbanSnapshots =
            new LinkedHashMap<>();
    private final Map<String, Long> recentEvents = Collections.synchronizedMap(
            new LinkedHashMap<>(DEDUP_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > DEDUP_CACHE_SIZE;
                }
            });
    private volatile boolean shutDown;

    public CoreGuildEventHub(
            Executor dispatchExecutor,
            Function<String, ExtensionDispatchGate> gateLookup,
            Logger logger) {
        this.dispatchExecutor = Objects.requireNonNull(dispatchExecutor, "dispatchExecutor must not be null");
        this.gateLookup = Objects.requireNonNull(gateLookup, "gateLookup must not be null");
        this.logger = Objects.requireNonNull(logger, "logger must not be null");
    }

    public DiscordGuildEventRegistrar createRegistrar(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        return new ExtensionRegistrar(extensionId);
    }

    public synchronized void clearExtension(String extensionId) {
        banListeners.remove(extensionId);
        unbanListeners.remove(extensionId);
        stagedBanSnapshots.remove(extensionId);
        stagedUnbanSnapshots.remove(extensionId);
    }

    public synchronized void beginReload(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        CopyOnWriteArrayList<Consumer<DiscordGuildBanEvent>> bans = banListeners.get(extensionId);
        stagedBanSnapshots.put(extensionId, bans == null ? List.of() : List.copyOf(bans));
        CopyOnWriteArrayList<Consumer<DiscordGuildUnbanEvent>> unbans = unbanListeners.get(extensionId);
        stagedUnbanSnapshots.put(extensionId, unbans == null ? List.of() : List.copyOf(unbans));
    }

    public synchronized void commitReload(String extensionId) {
        stagedBanSnapshots.remove(extensionId);
        stagedUnbanSnapshots.remove(extensionId);
    }

    public synchronized void rollbackReload(String extensionId) {
        List<Consumer<DiscordGuildBanEvent>> prevBans = stagedBanSnapshots.remove(extensionId);
        if (prevBans != null) {
            if (prevBans.isEmpty()) {
                banListeners.remove(extensionId);
            } else {
                banListeners.put(extensionId, new CopyOnWriteArrayList<>(prevBans));
            }
        }
        List<Consumer<DiscordGuildUnbanEvent>> prevUnbans = stagedUnbanSnapshots.remove(extensionId);
        if (prevUnbans != null) {
            if (prevUnbans.isEmpty()) {
                unbanListeners.remove(extensionId);
            } else {
                unbanListeners.put(extensionId, new CopyOnWriteArrayList<>(prevUnbans));
            }
        }
    }

    public synchronized void shutdown() {
        shutDown = true;
        banListeners.clear();
        unbanListeners.clear();
        stagedBanSnapshots.clear();
        stagedUnbanSnapshots.clear();
        recentEvents.clear();
    }

    @Override
    public void onGuildBan(GuildBanEvent event) {
        if (event == null) {
            return;
        }
        dispatchBan(event.getGuild().getIdLong(), event.getUser().getIdLong(), Instant.now());
    }

    @Override
    public void onGuildUnban(GuildUnbanEvent event) {
        if (event == null) {
            return;
        }
        dispatchUnban(event.getGuild().getIdLong(), event.getUser().getIdLong(), Instant.now());
    }

    public void dispatchBan(long guildId, long userId, Instant occurredAt) {
        if (shutDown || isDuplicate("BAN", guildId, userId, occurredAt)) {
            return;
        }
        DiscordGuildBanEvent apiEvent = new DiscordGuildBanEvent(guildId, userId, occurredAt);
        dispatchToAll(snapshotListeners(banListeners), apiEvent);
    }

    public void dispatchUnban(long guildId, long userId, Instant occurredAt) {
        if (shutDown || isDuplicate("UNBAN", guildId, userId, occurredAt)) {
            return;
        }
        DiscordGuildUnbanEvent apiEvent = new DiscordGuildUnbanEvent(guildId, userId, occurredAt);
        dispatchToAll(snapshotListeners(unbanListeners), apiEvent);
    }

    private boolean isDuplicate(String type, long guildId, long userId, Instant occurredAt) {
        long nowMillis = occurredAt.toEpochMilli();
        String key = type + ':' + guildId + ':' + userId;
        synchronized (recentEvents) {
            Long previous = recentEvents.get(key);
            if (previous != null && (nowMillis - previous) >= 0L
                    && (nowMillis - previous) < DEDUP_WINDOW_MILLIS) {
                return true;
            }
            recentEvents.put(key, nowMillis);
            return false;
        }
    }

    private synchronized <T> Map<String, CopyOnWriteArrayList<Consumer<T>>> snapshotListeners(
            Map<String, CopyOnWriteArrayList<Consumer<T>>> source) {
        Map<String, CopyOnWriteArrayList<Consumer<T>>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, CopyOnWriteArrayList<Consumer<T>>> entry : source.entrySet()) {
            copy.put(entry.getKey(), entry.getValue());
        }
        return copy;
    }

    private <T> void dispatchToAll(
            Map<String, CopyOnWriteArrayList<Consumer<T>>> snapshot, T event) {
        for (Map.Entry<String, CopyOnWriteArrayList<Consumer<T>>> entry : snapshot.entrySet()) {
            String extId = entry.getKey();
            ExtensionDispatchGate gate = gateLookup.apply(extId);
            if (gate == null || gate.getState() != ExtensionDispatchGate.LifecycleState.ENABLED) {
                continue;
            }
            for (Consumer<T> listener : entry.getValue()) {
                try {
                    dispatchExecutor.execute(() -> {
                        if (shutDown || gate.getState() != ExtensionDispatchGate.LifecycleState.ENABLED) {
                            return;
                        }
                        try {
                            listener.accept(event);
                        } catch (Throwable failure) {
                            logger.log(Level.WARNING,
                                    "Extension '" + extId + "' guild event listener failed", failure);
                        }
                    });
                } catch (RuntimeException rejected) {
                    logger.log(Level.WARNING,
                            "Could not schedule guild event for extension '" + extId + "'", rejected);
                }
            }
        }
    }

    private final class ExtensionRegistrar implements DiscordGuildEventRegistrar {
        private final String extensionId;

        private ExtensionRegistrar(String extensionId) {
            this.extensionId = extensionId;
        }

        @Override
        public void registerBanListener(Consumer<DiscordGuildBanEvent> listener) {
            Objects.requireNonNull(listener, "listener must not be null");
            synchronized (CoreGuildEventHub.this) {
                if (shutDown) {
                    return;
                }
                banListeners.computeIfAbsent(extensionId, ignored -> new CopyOnWriteArrayList<>())
                        .addIfAbsent(listener);
            }
        }

        @Override
        public void unregisterBanListener(Consumer<DiscordGuildBanEvent> listener) {
            if (listener == null) {
                return;
            }
            synchronized (CoreGuildEventHub.this) {
                CopyOnWriteArrayList<Consumer<DiscordGuildBanEvent>> list = banListeners.get(extensionId);
                if (list != null) {
                    list.remove(listener);
                }
            }
        }

        @Override
        public void registerUnbanListener(Consumer<DiscordGuildUnbanEvent> listener) {
            Objects.requireNonNull(listener, "listener must not be null");
            synchronized (CoreGuildEventHub.this) {
                if (shutDown) {
                    return;
                }
                unbanListeners.computeIfAbsent(extensionId, ignored -> new CopyOnWriteArrayList<>())
                        .addIfAbsent(listener);
            }
        }

        @Override
        public void unregisterUnbanListener(Consumer<DiscordGuildUnbanEvent> listener) {
            if (listener == null) {
                return;
            }
            synchronized (CoreGuildEventHub.this) {
                CopyOnWriteArrayList<Consumer<DiscordGuildUnbanEvent>> list = unbanListeners.get(extensionId);
                if (list != null) {
                    list.remove(listener);
                }
            }
        }
    }
}
