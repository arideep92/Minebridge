package com.minebridge.core.command.sync;

import com.minebridge.api.command.SlashCommandDefinition;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Coordinates per-scope Discord command synchronization, coalescing, revision tracking,
 * idle reversion reconciliation, and failure retries.
 */
public final class ScopeSyncCoordinator {

    public enum ScopeSyncState {
        CLEAN,
        DIRTY,
        SYNCING,
        UNAVAILABLE,
        FAILED_PERMANENT
    }

    public static final class ScopeStatus {
        private final Object lock = new Object();
        private List<SchemaSnapshot> desiredSnapshot = List.of();
        private List<SchemaSnapshot> lastSuccessfulSnapshot;
        private long desiredRevision;
        private long syncedRevision;
        private long inFlightRevision;
        private int consecutiveRetries;
        private ScopeSyncState state = ScopeSyncState.CLEAN;

        public synchronized ScopeSyncState getState() {
            synchronized (lock) {
                return state;
            }
        }

        public long getDesiredRevision() {
            synchronized (lock) {
                return desiredRevision;
            }
        }

        public long getSyncedRevision() {
            synchronized (lock) {
                return syncedRevision;
            }
        }

        public long getInFlightRevision() {
            synchronized (lock) {
                return inFlightRevision;
            }
        }
    }

    private final DiscordCommandSyncAdapter adapter;
    private final SyncRetryScheduler retryScheduler;
    private final Executor dispatchExecutor;
    private final Consumer<String> infoLogger;
    private final Consumer<String> warnLogger;
    private final Consumer<String> errorLogger;
    private final Map<ScopeKey, ScopeStatus> scopes = new ConcurrentHashMap<>();

    private volatile boolean initialized;
    private volatile boolean stopping;

    public ScopeSyncCoordinator(
            DiscordCommandSyncAdapter adapter,
            SyncRetryScheduler retryScheduler,
            Executor dispatchExecutor,
            Consumer<String> infoLogger,
            Consumer<String> warnLogger,
            Consumer<String> errorLogger) {
        this.adapter = Objects.requireNonNull(adapter, "adapter must not be null");
        this.retryScheduler = Objects.requireNonNull(retryScheduler, "retryScheduler must not be null");
        this.dispatchExecutor = Objects.requireNonNull(dispatchExecutor, "dispatchExecutor must not be null");
        this.infoLogger = Objects.requireNonNull(infoLogger, "infoLogger must not be null");
        this.warnLogger = Objects.requireNonNull(warnLogger, "warnLogger must not be null");
        this.errorLogger = Objects.requireNonNull(errorLogger, "errorLogger must not be null");
    }

    public void updateDesiredScope(ScopeKey scope, List<SchemaSnapshot> rawSnapshots) {
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(rawSnapshots, "rawSnapshots must not be null");

        List<SchemaSnapshot> canonical = canonicalize(rawSnapshots);
        ScopeStatus status = scopes.computeIfAbsent(scope, ignored -> new ScopeStatus());

        boolean shouldSchedule = false;
        synchronized (status.lock) {
            if (SchemaSnapshot.snapshotsSchemaEqual(status.desiredSnapshot, canonical)) {
                return;
            }
            status.desiredSnapshot = canonical;
            status.desiredRevision++;
            status.consecutiveRetries = 0;

            if (status.inFlightRevision == 0L
                    && status.lastSuccessfulSnapshot != null
                    && SchemaSnapshot.snapshotsSchemaEqual(canonical, status.lastSuccessfulSnapshot)) {
                // Idle reversion: reconcile revisions without issuing a REST call.
                status.syncedRevision = status.desiredRevision;
                status.state = ScopeSyncState.CLEAN;
                retryScheduler.cancel(scope);
                return;
            }

            if (status.state != ScopeSyncState.SYNCING) {
                status.state = ScopeSyncState.DIRTY;
            }
            shouldSchedule = initialized && !stopping && status.inFlightRevision == 0L;
        }

        if (shouldSchedule) {
            scheduleImmediate(scope);
        }
    }

    public void markInitializationComplete(Set<Long> connectedGuildIds) {
        Objects.requireNonNull(connectedGuildIds, "connectedGuildIds must not be null");
        if (stopping) {
            return;
        }
        Set<ScopeKey> toReconcile = new LinkedHashSet<>();
        toReconcile.add(ScopeKey.global());
        for (Long guildId : connectedGuildIds) {
            if (guildId != null && guildId > 0L) {
                toReconcile.add(ScopeKey.guild(guildId));
            }
        }
        toReconcile.addAll(scopes.keySet());

        initialized = true;

        for (ScopeKey scope : toReconcile) {
            ScopeStatus status = scopes.computeIfAbsent(scope, ignored -> new ScopeStatus());
            boolean schedule;
            synchronized (status.lock) {
                if (status.lastSuccessfulSnapshot == null) {
                    status.state = ScopeSyncState.DIRTY;
                    if (status.desiredRevision == 0L) {
                        // Force initial startup reconciliation even for empty connected guilds.
                        status.desiredRevision = 1L;
                    }
                    schedule = status.inFlightRevision == 0L;
                } else {
                    schedule = status.desiredRevision > status.syncedRevision && status.inFlightRevision == 0L;
                }
            }
            if (schedule) {
                scheduleImmediate(scope);
            }
        }
    }

    public void markGuildUnavailable(long guildId) {
        if (guildId <= 0L) {
            return;
        }
        ScopeKey key = ScopeKey.guild(guildId);
        ScopeStatus status = scopes.computeIfAbsent(key, ignored -> new ScopeStatus());
        synchronized (status.lock) {
            if (status.state != ScopeSyncState.SYNCING) {
                status.state = ScopeSyncState.UNAVAILABLE;
            }
            retryScheduler.cancel(key);
        }
    }

    public void markGuildAvailable(long guildId) {
        if (guildId <= 0L || stopping) {
            return;
        }
        ScopeKey key = ScopeKey.guild(guildId);
        ScopeStatus status = scopes.computeIfAbsent(key, ignored -> new ScopeStatus());
        boolean schedule = false;
        synchronized (status.lock) {
            if (status.state == ScopeSyncState.UNAVAILABLE) {
                status.state = ScopeSyncState.DIRTY;
                status.consecutiveRetries = 0;
                if (status.desiredRevision == status.syncedRevision) {
                    status.desiredRevision++;
                }
                schedule = initialized && status.inFlightRevision == 0L;
            }
        }
        if (schedule) {
            scheduleImmediate(key);
        }
    }

    public void triggerManualResync() {
        if (!initialized || stopping) {
            return;
        }
        for (Map.Entry<ScopeKey, ScopeStatus> entry : scopes.entrySet()) {
            ScopeKey scope = entry.getKey();
            ScopeStatus status = entry.getValue();
            boolean schedule;
            synchronized (status.lock) {
                if (status.state == ScopeSyncState.FAILED_PERMANENT
                        || status.state == ScopeSyncState.UNAVAILABLE
                        || status.desiredRevision > status.syncedRevision) {
                    status.state = ScopeSyncState.DIRTY;
                    status.consecutiveRetries = 0;
                    if (status.desiredRevision == status.syncedRevision) {
                        status.desiredRevision++;
                    }
                    schedule = status.inFlightRevision == 0L;
                } else {
                    schedule = false;
                }
            }
            if (schedule) {
                scheduleImmediate(scope);
            }
        }
    }

    public void reconcileAfterSessionRecreate() {
        if (!initialized || stopping) {
            return;
        }
        for (Map.Entry<ScopeKey, ScopeStatus> entry : scopes.entrySet()) {
            ScopeKey scope = entry.getKey();
            ScopeStatus status = entry.getValue();
            boolean schedule;
            synchronized (status.lock) {
                if (status.state == ScopeSyncState.DIRTY || status.state == ScopeSyncState.UNAVAILABLE) {
                    status.state = ScopeSyncState.DIRTY;
                    status.consecutiveRetries = 0;
                    schedule = status.inFlightRevision == 0L;
                } else {
                    schedule = false;
                }
            }
            if (schedule) {
                scheduleImmediate(scope);
            }
        }
    }

    public void stop() {
        stopping = true;
        retryScheduler.cancelAllAndStop();
    }

    public ScopeStatus getScopeStatus(ScopeKey scope) {
        return scopes.get(scope);
    }

    public int getDirtyScopeCount() {
        int count = 0;
        for (ScopeStatus status : scopes.values()) {
            ScopeSyncState state = status.getState();
            if (state == ScopeSyncState.DIRTY || state == ScopeSyncState.SYNCING) {
                count++;
            }
        }
        return count;
    }

    public int getUnavailableScopeCount() {
        int count = 0;
        for (ScopeStatus status : scopes.values()) {
            if (status.getState() == ScopeSyncState.UNAVAILABLE) {
                count++;
            }
        }
        return count;
    }

    private void scheduleImmediate(ScopeKey scope) {
        if (stopping || !initialized) {
            return;
        }
        dispatchExecutor.execute(() -> runSync(scope));
    }

    private void runSync(ScopeKey scope) {
        if (stopping || !initialized) {
            return;
        }
        ScopeStatus status = scopes.get(scope);
        if (status == null) {
            return;
        }

        final List<SchemaSnapshot> snapshot;
        final long revision;
        synchronized (status.lock) {
            if (stopping || status.inFlightRevision != 0L) {
                return;
            }
            if (status.lastSuccessfulSnapshot != null
                    && SchemaSnapshot.snapshotsSchemaEqual(status.desiredSnapshot, status.lastSuccessfulSnapshot)) {
                status.syncedRevision = status.desiredRevision;
                status.state = ScopeSyncState.CLEAN;
                return;
            }
            if (status.state == ScopeSyncState.FAILED_PERMANENT || status.state == ScopeSyncState.UNAVAILABLE) {
                return;
            }
            snapshot = status.desiredSnapshot;
            revision = status.desiredRevision;
            status.inFlightRevision = revision;
            status.state = ScopeSyncState.SYNCING;
        }

        List<SlashCommandDefinition> defs = new ArrayList<>(snapshot.size());
        for (SchemaSnapshot entry : snapshot) {
            defs.add(entry.getSchemaDefinition());
        }

        CompletableFuture<SyncOutcome> future;
        try {
            future = adapter.bulkOverwrite(scope, defs);
        } catch (Throwable t) {
            handleSyncResult(scope, snapshot, revision, SyncOutcome.coreError(t.getMessage()));
            return;
        }

        future.whenComplete((outcome, error) -> {
            SyncOutcome resolved = outcome != null
                    ? outcome
                    : SyncOutcome.transientFailure(error != null ? error.getMessage() : "unknown error");
            handleSyncResult(scope, snapshot, revision, resolved);
        });
    }

    private void handleSyncResult(
            ScopeKey scope,
            List<SchemaSnapshot> syncedSnapshot,
            long revision,
            SyncOutcome outcome) {
        ScopeStatus status = scopes.get(scope);
        if (status == null) {
            return;
        }

        boolean scheduleNext = false;
        boolean scheduleRetry = false;
        int retryAttempt = 0;
        long retryFloorMs = 0L;

        synchronized (status.lock) {
            if (status.inFlightRevision != revision) {
                return;
            }
            status.inFlightRevision = 0L;

            if (outcome.status() == SyncOutcome.Status.SUCCESS) {
                status.lastSuccessfulSnapshot = syncedSnapshot;
                status.syncedRevision = revision;
                status.consecutiveRetries = 0;
                if (status.desiredRevision > revision) {
                    if (SchemaSnapshot.snapshotsSchemaEqual(status.desiredSnapshot, syncedSnapshot)) {
                        status.syncedRevision = status.desiredRevision;
                        status.state = ScopeSyncState.CLEAN;
                    } else {
                        status.state = ScopeSyncState.DIRTY;
                        scheduleNext = !stopping && initialized;
                    }
                } else {
                    status.state = ScopeSyncState.CLEAN;
                }
                infoLogger.accept("Synchronized " + syncedSnapshot.size() + " command(s) for " + scope);
            } else {
                switch (outcome.status()) {
                    case INVALID_PAYLOAD -> {
                        status.state = ScopeSyncState.FAILED_PERMANENT;
                        logInvalidPayload(scope, syncedSnapshot, outcome);
                    }
                    case ACCESS_DENIED -> {
                        status.state = ScopeSyncState.FAILED_PERMANENT;
                        errorLogger.accept("Permanent access failure syncing " + scope + ": "
                                + outcome.diagnosticMessage());
                    }
                    case UNKNOWN_GUILD -> {
                        status.state = ScopeSyncState.UNAVAILABLE;
                        warnLogger.accept("Guild scope unavailable (" + scope + "): "
                                + outcome.diagnosticMessage());
                    }
                    case RATE_LIMITED, TRANSIENT_FAILURE, CORE_ERROR -> {
                        status.state = ScopeSyncState.DIRTY;
                        retryAttempt = status.consecutiveRetries++;
                        retryFloorMs = outcome.retryAfterMillis();
                        scheduleRetry = !stopping && initialized;
                        warnLogger.accept("Transient sync failure for " + scope + " (attempt "
                                + (retryAttempt + 1) + "): " + outcome.diagnosticMessage());
                    }
                    case SUCCESS -> {
                        // Handled above
                    }
                }
            }
        }

        if (scheduleNext) {
            scheduleImmediate(scope);
        } else if (scheduleRetry) {
            retryScheduler.schedule(scope, retryAttempt, retryFloorMs, () -> runSync(scope));
        }
    }

    private void logInvalidPayload(
            ScopeKey scope, List<SchemaSnapshot> snapshot, SyncOutcome outcome) {
        if (outcome.offendingCommandName().isPresent()) {
            String cmdName = outcome.offendingCommandName().get();
            String owner = snapshot.stream()
                    .filter(s -> s.getCommandName().equals(cmdName))
                    .map(SchemaSnapshot::getOwnerExtensionId)
                    .findFirst()
                    .orElse("unknown");
            errorLogger.accept("Discord rejected command '" + cmdName + "' owned by extension '"
                    + owner + "' in " + scope + ": " + outcome.diagnosticMessage());
            return;
        }
        StringBuilder candidates = new StringBuilder();
        for (SchemaSnapshot entry : snapshot) {
            if (!candidates.isEmpty()) {
                candidates.append(", ");
            }
            candidates.append(entry.getCommandName()).append(" (").append(entry.getOwnerExtensionId()).append(')');
        }
        errorLogger.accept("Discord rejected payload in " + scope + " (candidates: [" + candidates
                + "]): " + outcome.diagnosticMessage());
    }

    private static List<SchemaSnapshot> canonicalize(List<SchemaSnapshot> raw) {
        if (raw.isEmpty()) {
            return List.of();
        }
        List<SchemaSnapshot> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(SchemaSnapshot::getCommandName));
        return List.copyOf(sorted);
    }
}
