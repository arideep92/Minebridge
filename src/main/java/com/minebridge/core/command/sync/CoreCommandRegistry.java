package com.minebridge.core.command.sync;

import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.core.command.dispatch.CommandRouter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Authoritative Core command registry enforcing extension ownership, scope collisions,
 * aggregate 100-command scope limits, enable/reload staging transactions, and router/sync updates.
 *
 * <p>Never holds {@link #registryLock} while invoking extension callbacks or Discord REST requests.
 */
public final class CoreCommandRegistry {

    public static final int MAX_COMMANDS_PER_SCOPE = 100;

    public enum ExtensionRegistrationState {
        NOT_ENABLED,
        ENABLING,
        ENABLED,
        RELOADING,
        DISABLING,
        DISABLED
    }

    private record EntryKey(ScopeKey scope, String commandName) {
    }

    private record OwnedCommand(String ownerId, SlashCommandDefinition definition) {
    }

    private static final class ExtensionRecord {
        private ExtensionRegistrationState state = ExtensionRegistrationState.NOT_ENABLED;
        private long generation = 1L;
        private long previousGeneration = 1L;
        private boolean transactionActive;
        private Map<EntryKey, SlashCommandDefinition> stagedEntries;
    }

    private final Object registryLock = new Object();
    private final Map<EntryKey, OwnedCommand> committedEntries = new LinkedHashMap<>();
    private final Map<String, ExtensionRecord> extensions = new HashMap<>();
    private final CommandRouter router;
    private final ScopeSyncCoordinator syncCoordinator;
    private boolean shuttingDown;

    public CoreCommandRegistry(CommandRouter router, ScopeSyncCoordinator syncCoordinator) {
        this.router = Objects.requireNonNull(router, "router must not be null");
        this.syncCoordinator = Objects.requireNonNull(syncCoordinator, "syncCoordinator must not be null");
    }

    public SlashCommandRegistrar createRegistrar(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
        }
        return new ExtensionRegistrar(extensionId);
    }

    public long beginEnable(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            if (shuttingDown) {
                throw new IllegalStateException("Command registry is shutting down");
            }
            ExtensionRecord record = extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
            record.state = ExtensionRegistrationState.ENABLING;
            record.generation++;
            record.transactionActive = true;
            record.stagedEntries = new LinkedHashMap<>();
            return record.generation;
        }
    }

    public void commitEnable(String extensionId) {
        commitTransaction(extensionId, ExtensionRegistrationState.ENABLED);
    }

    public void rollbackEnable(String extensionId) {
        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            if (record != null) {
                record.generation = record.previousGeneration;
                record.transactionActive = false;
                record.stagedEntries = null;
                record.state = ExtensionRegistrationState.DISABLED;
            }
        }
    }

    public long beginReload(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            if (shuttingDown) {
                throw new IllegalStateException("Command registry is shutting down");
            }
            ExtensionRecord record = extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
            record.state = ExtensionRegistrationState.RELOADING;
            record.previousGeneration = record.generation;
            record.generation++;
            record.transactionActive = true;
            record.stagedEntries = copyCommittedForOwner(extensionId);
            return record.generation;
        }
    }

    public void commitReload(String extensionId) {
        commitTransaction(extensionId, ExtensionRegistrationState.ENABLED);
    }

    public void rollbackReload(String extensionId) {
        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            if (record != null) {
                record.generation = record.previousGeneration;
                record.transactionActive = false;
                record.stagedEntries = null;
                record.state = shuttingDown
                        ? ExtensionRegistrationState.DISABLING
                        : ExtensionRegistrationState.ENABLED;
                publishRouterSnapshotLocked();
            }
        }
    }

    public void disableExtension(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        Set<ScopeKey> affectedScopes = new LinkedHashSet<>();
        Map<ScopeKey, List<SchemaSnapshot>> snapshotsToPush = new LinkedHashMap<>();

        synchronized (registryLock) {
            ExtensionRecord record = extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
            record.state = ExtensionRegistrationState.DISABLED;
            record.generation++;
            record.transactionActive = false;
            record.stagedEntries = null;

            committedEntries.entrySet().removeIf(entry -> {
                if (entry.getValue().ownerId().equals(extensionId)) {
                    affectedScopes.add(entry.getKey().scope());
                    return true;
                }
                return false;
            });

            if (!affectedScopes.isEmpty()) {
                publishRouterSnapshotLocked();
                for (ScopeKey scope : affectedScopes) {
                    snapshotsToPush.put(scope, buildScopeSnapshotsLocked(scope));
                }
            }
        }

        for (Map.Entry<ScopeKey, List<SchemaSnapshot>> entry : snapshotsToPush.entrySet()) {
            syncCoordinator.updateDesiredScope(entry.getKey(), entry.getValue());
        }
    }

    /**
     * Marks the registry as shutting down and transitions all active/non-disabled extension
     * records to {@link ExtensionRegistrationState#DISABLING} so registrar mutations are rejected
     * immediately without waiting for {@link #clearAllOnShutdown()}.
     */
    public void beginShutdown() {
        synchronized (registryLock) {
            shuttingDown = true;
            for (ExtensionRecord record : extensions.values()) {
                if (record.state != ExtensionRegistrationState.DISABLED) {
                    record.state = ExtensionRegistrationState.DISABLING;
                }
            }
        }
    }

    public void clearAllOnShutdown() {
        synchronized (registryLock) {
            shuttingDown = true;
            for (ExtensionRecord record : extensions.values()) {
                record.state = ExtensionRegistrationState.DISABLED;
                record.transactionActive = false;
                record.stagedEntries = null;
            }
            committedEntries.clear();
            router.clear();
        }
    }

    private void commitTransaction(String extensionId, ExtensionRegistrationState targetState) {
        Set<ScopeKey> affectedScopes = new LinkedHashSet<>();
        Map<ScopeKey, List<SchemaSnapshot>> snapshotsToPush = new LinkedHashMap<>();

        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            if (shuttingDown
                    || record == null
                    || !record.transactionActive
                    || record.state == ExtensionRegistrationState.DISABLING
                    || record.state == ExtensionRegistrationState.DISABLED) {
                throw new IllegalStateException("No active transaction for extension '" + extensionId + "'");
            }
            Map<EntryKey, SlashCommandDefinition> staged = record.stagedEntries;
            Map<EntryKey, OwnedCommand> candidate = buildCandidateWithReplacedOwnerLocked(extensionId, staged);
            validateScopeLimits(candidate.keySet());

            for (EntryKey key : committedEntries.keySet()) {
                if (committedEntries.get(key).ownerId().equals(extensionId)) {
                    affectedScopes.add(key.scope());
                }
            }
            for (EntryKey key : staged.keySet()) {
                affectedScopes.add(key.scope());
            }

            committedEntries.clear();
            committedEntries.putAll(candidate);
            record.transactionActive = false;
            record.stagedEntries = null;
            record.state = targetState;

            publishRouterSnapshotLocked();
            for (ScopeKey scope : affectedScopes) {
                snapshotsToPush.put(scope, buildScopeSnapshotsLocked(scope));
            }
        }

        for (Map.Entry<ScopeKey, List<SchemaSnapshot>> entry : snapshotsToPush.entrySet()) {
            syncCoordinator.updateDesiredScope(entry.getKey(), entry.getValue());
        }
    }

    public int getCommittedCommandCount(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            int count = 0;
            for (OwnedCommand entry : committedEntries.values()) {
                if (entry.ownerId().equals(extensionId)) {
                    count++;
                }
            }
            return count;
        }
    }

    private Map<EntryKey, SlashCommandDefinition> copyCommittedForOwner(String extensionId) {
        Map<EntryKey, SlashCommandDefinition> copy = new LinkedHashMap<>();
        for (Map.Entry<EntryKey, OwnedCommand> entry : committedEntries.entrySet()) {
            if (entry.getValue().ownerId().equals(extensionId)) {
                copy.put(entry.getKey(), entry.getValue().definition());
            }
        }
        return copy;
    }

    private Map<EntryKey, OwnedCommand> buildCandidateWithReplacedOwnerLocked(
            String extensionId, Map<EntryKey, SlashCommandDefinition> ownerEntries) {
        Map<EntryKey, OwnedCommand> candidate = new LinkedHashMap<>();
        for (Map.Entry<EntryKey, OwnedCommand> entry : committedEntries.entrySet()) {
            if (!entry.getValue().ownerId().equals(extensionId)) {
                candidate.put(entry.getKey(), entry.getValue());
            }
        }
        for (Map.Entry<EntryKey, SlashCommandDefinition> entry : ownerEntries.entrySet()) {
            OwnedCommand existing = candidate.get(entry.getKey());
            if (existing != null) {
                throw new IllegalStateException(
                        "Command '" + entry.getKey().commandName() + "' in " + entry.getKey().scope()
                                + " is already owned by extension '" + existing.ownerId() + "'");
            }
            candidate.put(entry.getKey(), new OwnedCommand(extensionId, entry.getValue()));
        }
        return candidate;
    }

    private void publishRouterSnapshotLocked() {
        Map<ScopeKey, Map<String, CommandRouter.RoutedCommand>> routerMap = new HashMap<>();
        for (Map.Entry<EntryKey, OwnedCommand> entry : committedEntries.entrySet()) {
            ScopeKey scope = entry.getKey().scope();
            String name = entry.getKey().commandName();
            String ownerId = entry.getValue().ownerId();
            ExtensionRecord record = extensions.get(ownerId);
            long generation = record != null ? record.generation : 1L;
            routerMap
                    .computeIfAbsent(scope, ignored -> new HashMap<>())
                    .put(name, CommandRouter.RoutedCommand.from(
                            ownerId, generation, entry.getValue().definition()));
        }
        router.publishSnapshot(routerMap);
    }

    private List<SchemaSnapshot> buildScopeSnapshotsLocked(ScopeKey scope) {
        Map<String, SchemaSnapshot> deduplicatedByName = new LinkedHashMap<>();
        for (Map.Entry<EntryKey, OwnedCommand> entry : committedEntries.entrySet()) {
            if (entry.getKey().scope().equals(scope)) {
                deduplicatedByName.put(
                        entry.getKey().commandName(),
                        SchemaSnapshot.of(entry.getValue().ownerId(), entry.getValue().definition()));
            }
        }
        return List.copyOf(deduplicatedByName.values());
    }

    private static void validateScopeLimits(Set<EntryKey> keys) {
        Map<ScopeKey, Integer> counts = new HashMap<>();
        for (EntryKey key : keys) {
            int count = counts.merge(key.scope(), 1, Integer::sum);
            if (count > MAX_COMMANDS_PER_SCOPE) {
                throw new IllegalStateException(
                        "Discord command limit (" + MAX_COMMANDS_PER_SCOPE + ") exceeded for " + key.scope());
            }
        }
    }

    private final class ExtensionRegistrar implements SlashCommandRegistrar {
        private final String extensionId;

        private ExtensionRegistrar(String extensionId) {
            this.extensionId = extensionId;
        }

        @Override
        public void registerAll(Collection<SlashCommandDefinition> commands) {
            Objects.requireNonNull(commands, "commands must not be null");
            Map<EntryKey, SlashCommandDefinition> batch = new LinkedHashMap<>();
            for (SlashCommandDefinition def : commands) {
                Objects.requireNonNull(def, "commands must not contain null");
                for (ScopeKey scope : ScopeKey.from(def.getScope())) {
                    EntryKey key = new EntryKey(scope, def.getName());
                    if (batch.put(key, def) != null) {
                        throw new IllegalArgumentException(
                                "Duplicate command '" + def.getName() + "' in scope " + scope);
                    }
                }
            }

            Map<ScopeKey, List<SchemaSnapshot>> snapshotsToPush = new LinkedHashMap<>();
            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                Map<EntryKey, OwnedCommand> candidate = buildCandidateWithReplacedOwnerLocked(extensionId, batch);
                validateScopeLimits(candidate.keySet());

                if (record.transactionActive) {
                    record.stagedEntries = batch;
                    return;
                }

                Set<ScopeKey> affected = new LinkedHashSet<>();
                for (EntryKey key : committedEntries.keySet()) {
                    if (committedEntries.get(key).ownerId().equals(extensionId)) {
                        affected.add(key.scope());
                    }
                }
                affected.addAll(batch.keySet().stream().map(EntryKey::scope).toList());

                committedEntries.clear();
                committedEntries.putAll(candidate);
                publishRouterSnapshotLocked();
                for (ScopeKey scope : affected) {
                    snapshotsToPush.put(scope, buildScopeSnapshotsLocked(scope));
                }
            }

            for (Map.Entry<ScopeKey, List<SchemaSnapshot>> entry : snapshotsToPush.entrySet()) {
                syncCoordinator.updateDesiredScope(entry.getKey(), entry.getValue());
            }
        }

        @Override
        public void register(SlashCommandDefinition command) {
            Objects.requireNonNull(command, "command must not be null");
            List<ScopeKey> scopes = ScopeKey.from(command.getScope());
            Map<ScopeKey, List<SchemaSnapshot>> snapshotsToPush = new LinkedHashMap<>();

            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                Map<EntryKey, SlashCommandDefinition> working = record.transactionActive
                        ? new LinkedHashMap<>(record.stagedEntries)
                        : copyCommittedForOwner(extensionId);

                for (ScopeKey scope : scopes) {
                    working.put(new EntryKey(scope, command.getName()), command);
                }

                Map<EntryKey, OwnedCommand> candidate = buildCandidateWithReplacedOwnerLocked(extensionId, working);
                validateScopeLimits(candidate.keySet());

                if (record.transactionActive) {
                    record.stagedEntries = working;
                    return;
                }

                committedEntries.clear();
                committedEntries.putAll(candidate);
                publishRouterSnapshotLocked();
                for (ScopeKey scope : scopes) {
                    snapshotsToPush.put(scope, buildScopeSnapshotsLocked(scope));
                }
            }

            for (Map.Entry<ScopeKey, List<SchemaSnapshot>> entry : snapshotsToPush.entrySet()) {
                syncCoordinator.updateDesiredScope(entry.getKey(), entry.getValue());
            }
        }

        @Override
        public boolean unregister(String commandName, CommandScope scope) {
            Objects.requireNonNull(commandName, "commandName must not be null");
            Objects.requireNonNull(scope, "scope must not be null");
            List<ScopeKey> scopes = ScopeKey.from(scope);
            boolean removed = false;
            Map<ScopeKey, List<SchemaSnapshot>> snapshotsToPush = new LinkedHashMap<>();

            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                if (record.transactionActive) {
                    for (ScopeKey sk : scopes) {
                        if (record.stagedEntries.remove(new EntryKey(sk, commandName)) != null) {
                            removed = true;
                        }
                    }
                    return removed;
                }

                for (ScopeKey sk : scopes) {
                    EntryKey key = new EntryKey(sk, commandName);
                    OwnedCommand existing = committedEntries.get(key);
                    if (existing != null && existing.ownerId().equals(extensionId)) {
                        committedEntries.remove(key);
                        removed = true;
                        snapshotsToPush.put(sk, buildScopeSnapshotsLocked(sk));
                    }
                }
                if (removed) {
                    publishRouterSnapshotLocked();
                }
            }

            for (Map.Entry<ScopeKey, List<SchemaSnapshot>> entry : snapshotsToPush.entrySet()) {
                syncCoordinator.updateDesiredScope(entry.getKey(), entry.getValue());
            }
            return removed;
        }

        @Override
        public void unregisterAll() {
            Set<ScopeKey> affected = new LinkedHashSet<>();
            Map<ScopeKey, List<SchemaSnapshot>> snapshotsToPush = new LinkedHashMap<>();

            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                if (record.transactionActive) {
                    record.stagedEntries.clear();
                    return;
                }

                committedEntries.entrySet().removeIf(entry -> {
                    if (entry.getValue().ownerId().equals(extensionId)) {
                        affected.add(entry.getKey().scope());
                        return true;
                    }
                    return false;
                });

                if (!affected.isEmpty()) {
                    publishRouterSnapshotLocked();
                    for (ScopeKey scope : affected) {
                        snapshotsToPush.put(scope, buildScopeSnapshotsLocked(scope));
                    }
                }
            }

            for (Map.Entry<ScopeKey, List<SchemaSnapshot>> entry : snapshotsToPush.entrySet()) {
                syncCoordinator.updateDesiredScope(entry.getKey(), entry.getValue());
            }
        }

        @Override
        public List<SlashCommandDefinition> getRegisteredCommands() {
            synchronized (registryLock) {
                ExtensionRecord record = extensions.get(extensionId);
                Collection<SlashCommandDefinition> values;
                if (record != null && record.transactionActive && record.stagedEntries != null) {
                    values = record.stagedEntries.values();
                } else {
                    values = copyCommittedForOwner(extensionId).values();
                }
                List<SlashCommandDefinition> deduplicated = new ArrayList<>();
                for (SlashCommandDefinition def : values) {
                    if (!deduplicated.contains(def)) {
                        deduplicated.add(def);
                    }
                }
                return List.copyOf(deduplicated);
            }
        }

        private ExtensionRecord requireMutableRecordLocked() {
            ExtensionRecord record = extensions.get(extensionId);
            if (shuttingDown
                    || record == null
                    || record.state == ExtensionRegistrationState.NOT_ENABLED
                    || record.state == ExtensionRegistrationState.DISABLING
                    || record.state == ExtensionRegistrationState.DISABLED) {
                throw new IllegalStateException(
                        "Extension '" + extensionId + "' is not in an enabled or reloading state");
            }
            return record;
        }
    }
}
