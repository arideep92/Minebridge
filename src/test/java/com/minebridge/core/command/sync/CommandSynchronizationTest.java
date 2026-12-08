package com.minebridge.core.command.sync;

import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandHandler;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.core.command.dispatch.CommandRouter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandSynchronizationTest {

    private static SlashCommandDefinition command(String name, String desc, CommandScope scope, SlashCommandHandler handler) {
        return SlashCommandDefinition.builder()
                .name(name)
                .description(desc)
                .scope(scope)
                .handler(handler)
                .build();
    }

    @Test
    void enforcesOwnershipCollisionsEnableReloadRollbackAnd100CommandLimit() {
        RecordingAdapter adapter = new RecordingAdapter();
        ScheduledExecutorService retryExec = Executors.newSingleThreadScheduledExecutor();
        try {
            ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                    adapter,
                    new SyncRetryScheduler(retryExec, 10L, 100L, b -> 0L),
                    Runnable::run,
                    msg -> {},
                    msg -> {},
                    msg -> {});
            CommandRouter router = new CommandRouter();
            CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);

            SlashCommandRegistrar extA = registry.createRegistrar("ext-a");
            SlashCommandRegistrar extB = registry.createRegistrar("ext-b");

            // Cannot mutate before enable
            assertThrows(IllegalStateException.class,
                    () -> extA.register(command("ping", "Ping", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));

            // Failed enable rolls back all staged commands without syncing
            registry.beginEnable("ext-a");
            extA.register(command("ping", "Ping", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null)));
            registry.rollbackEnable("ext-a");
            assertTrue(extA.getRegisteredCommands().isEmpty());
            assertTrue(router.resolveSlash(ScopeKey.global(), "ping", null, null).isEmpty());

            // Successful enable commits and routes
            registry.beginEnable("ext-a");
            extA.register(command("ping", "Ping", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null)));
            registry.commitEnable("ext-a");
            assertEquals(1, extA.getRegisteredCommands().size());
            assertTrue(router.resolveSlash(ScopeKey.global(), "ping", null, null).isPresent());

            // Cross-extension collision rejected; different guild allowed
            registry.beginEnable("ext-b");
            assertThrows(IllegalStateException.class, () -> extB.register(
                    command("ping", "Shadow", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));
            extB.register(command("ping", "Guild Ping", CommandScope.guild(100L), ctx -> CompletableFuture.completedFuture(null)));
            registry.commitEnable("ext-b");

            // Failed reload preserves prior committed commands
            registry.beginReload("ext-a");
            extA.registerAll(List.of(command("other", "Other", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));
            registry.rollbackReload("ext-a");
            assertEquals("ping", extA.getRegisteredCommands().get(0).getName());
            assertTrue(router.resolveSlash(ScopeKey.global(), "ping", null, null).isPresent());

            // Aggregate 100-command global limit
            List<SlashCommandDefinition> ninetyNine = new ArrayList<>();
            for (int i = 0; i < 99; i++) {
                ninetyNine.add(command("c" + i, "Cmd " + i, CommandScope.global(), ctx -> CompletableFuture.completedFuture(null)));
            }
            extB.registerAll(List.of(
                    command("ping", "Guild Ping", CommandScope.guild(100L), ctx -> CompletableFuture.completedFuture(null))));
            // extA has 1 global ("ping"); adding 99 more from extB hits 100 total
            List<SlashCommandDefinition> withGlobals = new ArrayList<>(ninetyNine);
            extB.registerAll(withGlobals);

            assertThrows(IllegalStateException.class, () -> extB.register(
                    command("overflow", "Over", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));
        } finally {
            retryExec.shutdownNow();
        }
    }

    @Test
    void initializationGateReconcilesEmptyGuildsAndSkipsHandlerOnlyUpdates() {
        RecordingAdapter adapter = new RecordingAdapter();
        ScheduledExecutorService retryExec = Executors.newSingleThreadScheduledExecutor();
        try {
            ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                    adapter,
                    new SyncRetryScheduler(retryExec, 10L, 100L, b -> 0L),
                    Runnable::run,
                    msg -> {},
                    msg -> {},
                    msg -> {});
            CommandRouter router = new CommandRouter();
            CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);

            SlashCommandHandler handler1 = ctx -> CompletableFuture.completedFuture(null);
            SlashCommandHandler handler2 = ctx -> CompletableFuture.completedFuture(null);

            SlashCommandRegistrar extA = registry.createRegistrar("ext-a");
            registry.beginEnable("ext-a");
            extA.register(command("ping", "Ping", CommandScope.global(), handler1));
            registry.commitEnable("ext-a");

            // Nothing synced before initialization completes
            assertEquals(0, adapter.calls.size());

            // Complete initialization with connected guild 500 (which has 0 local commands)
            sync.markInitializationComplete(Set.of(500L));
            assertEquals(2, adapter.calls.size()); // GLOBAL (1 cmd) + GUILD(500) (0 cmds empty overwrite)
            assertEquals(List.of(), adapter.lastCommandsFor(ScopeKey.guild(500L)).stream().map(SlashCommandDefinition::getName).toList());
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.global()).getState());

            // Handler-only replacement updates router without issuing a REST sync
            int callsBefore = adapter.calls.size();
            extA.register(command("ping", "Ping", CommandScope.global(), handler2));
            assertEquals(callsBefore, adapter.calls.size());
            assertSame(handler2, router.resolveSlash(ScopeKey.global(), "ping", null, null).orElseThrow().handler());

            // Disable removes commands and syncs empty global scope
            registry.disableExtension("ext-a");
            assertEquals(callsBefore + 1, adapter.calls.size());
            assertTrue(adapter.lastCommandsFor(ScopeKey.global()).isEmpty());
        } finally {
            retryExec.shutdownNow();
        }
    }

    @Test
    void handlesInFlightMutationIdleReversionAndErrorRecovery() {
        RecordingAdapter adapter = new RecordingAdapter();
        adapter.holdNext(ScopeKey.global());
        ScheduledExecutorService retryExec = Executors.newSingleThreadScheduledExecutor();
        List<String> errors = new ArrayList<>();
        try {
            ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                    adapter,
                    new SyncRetryScheduler(retryExec, 10L, 100L, b -> 0L),
                    Runnable::run,
                    msg -> {},
                    msg -> {},
                    errors::add);
            CommandRouter router = new CommandRouter();
            CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);

            SlashCommandRegistrar extA = registry.createRegistrar("ext-a");
            registry.beginEnable("ext-a");
            extA.register(command("v1", "V1", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null)));
            registry.commitEnable("ext-a");

            sync.markInitializationComplete(Set.of());
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.SYNCING,
                    sync.getScopeStatus(ScopeKey.global()).getState());

            // Mutate while sync is in flight
            extA.registerAll(List.of(command("v2", "V2", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));
            adapter.releaseHeld(ScopeKey.global(), SyncOutcome.success());

            // Follow-up sync for v2 ran automatically and is now CLEAN
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.global()).getState());
            assertEquals(List.of("v2"),
                    adapter.lastCommandsFor(ScopeKey.global()).stream().map(SlashCommandDefinition::getName).toList());

            // Change to v3 and revert to v2 while idle (hold or intercept: test idle reversion)
            adapter.holdNext(ScopeKey.global());
            extA.registerAll(List.of(command("v3", "V3", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));
            adapter.releaseHeld(ScopeKey.global(), SyncOutcome.transientFailure("503"));
            // Now status is DIRTY (v3 failed), revert back to v2 which matches lastSuccessfulSnapshot!
            extA.registerAll(List.of(command("v2", "V2", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null))));
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.global()).getState());
            assertEquals(sync.getScopeStatus(ScopeKey.global()).getDesiredRevision(),
                    sync.getScopeStatus(ScopeKey.global()).getSyncedRevision());

            // 10004 Unknown Guild -> UNAVAILABLE, then markGuildAvailable -> DIRTY & synced
            adapter.setNextOutcome(ScopeKey.guild(900L), SyncOutcome.unknownGuild("10004"));
            extA.register(command("gcmd", "Guild", CommandScope.guild(900L), ctx -> CompletableFuture.completedFuture(null)));
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.UNAVAILABLE,
                    sync.getScopeStatus(ScopeKey.guild(900L)).getState());

            adapter.setNextOutcome(ScopeKey.guild(900L), SyncOutcome.success());
            sync.markGuildAvailable(900L);
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(900L)).getState());

            // 403 / 50001 -> FAILED_PERMANENT, not cleared by markGuildAvailable, cleared by manual resync
            adapter.setNextOutcome(ScopeKey.guild(900L), SyncOutcome.accessDenied("50001"));
            extA.register(command("gcmd2", "Guild 2", CommandScope.guild(900L), ctx -> CompletableFuture.completedFuture(null)));
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.FAILED_PERMANENT,
                    sync.getScopeStatus(ScopeKey.guild(900L)).getState());
            sync.markGuildAvailable(900L);
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.FAILED_PERMANENT,
                    sync.getScopeStatus(ScopeKey.guild(900L)).getState());

            adapter.setNextOutcome(ScopeKey.guild(900L), SyncOutcome.success());
            sync.triggerManualResync();
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(900L)).getState());

            // 400 Invalid payload with ambiguous attribution logs candidate list without blaming single owner
            adapter.setNextOutcome(ScopeKey.global(), SyncOutcome.invalidPayload(Optional.empty(), "Bad payload"));
            extA.register(command("bad", "Bad", CommandScope.global(), ctx -> CompletableFuture.completedFuture(null)));
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.FAILED_PERMANENT,
                    sync.getScopeStatus(ScopeKey.global()).getState());
            assertTrue(errors.stream().anyMatch(e -> e.contains("candidates:")));
            assertFalse(errors.isEmpty());
        } finally {
            retryExec.shutdownNow();
        }
    }

    private static final class RecordingAdapter implements DiscordCommandSyncAdapter {
        private record Call(ScopeKey scope, List<SlashCommandDefinition> commands) {}

        private final List<Call> calls = new ArrayList<>();
        private final Map<ScopeKey, CompletableFuture<SyncOutcome>> held = new ConcurrentHashMap<>();
        private final Map<ScopeKey, SyncOutcome> nextOutcomes = new ConcurrentHashMap<>();

        void holdNext(ScopeKey scope) {
            held.put(scope, new CompletableFuture<>());
        }

        void releaseHeld(ScopeKey scope, SyncOutcome outcome) {
            CompletableFuture<SyncOutcome> future = held.remove(scope);
            if (future != null) {
                future.complete(outcome);
            }
        }

        void setNextOutcome(ScopeKey scope, SyncOutcome outcome) {
            nextOutcomes.put(scope, outcome);
        }

        List<SlashCommandDefinition> lastCommandsFor(ScopeKey scope) {
            for (int i = calls.size() - 1; i >= 0; i--) {
                if (calls.get(i).scope().equals(scope)) {
                    return calls.get(i).commands();
                }
            }
            return List.of();
        }

        @Override
        public CompletableFuture<SyncOutcome> bulkOverwrite(ScopeKey scope, List<SlashCommandDefinition> commands) {
            calls.add(new Call(scope, List.copyOf(commands)));
            CompletableFuture<SyncOutcome> heldFuture = held.get(scope);
            if (heldFuture != null) {
                return heldFuture;
            }
            SyncOutcome custom = nextOutcomes.remove(scope);
            return CompletableFuture.completedFuture(custom != null ? custom : SyncOutcome.success());
        }
    }
}
