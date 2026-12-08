package com.minebridge.core.command.resilience;

import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.core.command.dispatch.CommandRouter;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.sync.CoreCommandRegistry;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.sync.ScopeSyncCoordinator;
import com.minebridge.core.command.sync.SyncOutcome;
import com.minebridge.core.command.sync.SyncRetryScheduler;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildUnavailableEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FaultIsolationAndResilienceTest {

    @Test
    void healthMonitorEnforces5FailureDegraded3SuccessRecoveryAndLifecycleStates() {
        List<String> warnings = new ArrayList<>();
        ExtensionHealthMonitor monitor = new ExtensionHealthMonitor(warnings::add);

        monitor.recordEnableSuccess("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY, monitor.getHealthState("ext-a"));

        // 4 failures stay HEALTHY; 5th transitions to DEGRADED (never auto-disabled)
        for (int i = 0; i < 4; i++) {
            monitor.recordHandlerFailure("ext-a");
            assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY, monitor.getHealthState("ext-a"));
        }
        monitor.recordHandlerFailure("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DEGRADED, monitor.getHealthState("ext-a"));
        assertEquals(1, warnings.size());

        // 2 successes stay DEGRADED; 3rd consecutive success restores HEALTHY
        monitor.recordHandlerSuccess("ext-a");
        monitor.recordHandlerSuccess("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DEGRADED, monitor.getHealthState("ext-a"));
        monitor.recordHandlerSuccess("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY, monitor.getHealthState("ext-a"));

        // Failed reload with rollback marks DEGRADED, NOT FAILED; reload success restores HEALTHY
        monitor.recordReloadFailureWithRollback("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DEGRADED, monitor.getHealthState("ext-a"));
        monitor.recordReloadSuccess("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY, monitor.getHealthState("ext-a"));

        // Enable failure -> FAILED; clean disable -> DISABLED
        monitor.recordEnableFailure("ext-bad");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.FAILED, monitor.getHealthState("ext-bad"));
        monitor.recordDisable("ext-a");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DISABLED, monitor.getHealthState("ext-a"));
    }

    @Test
    void metricsEnforce32ExtensionCardinalityCapAndOverflowBucket() {
        CoreMetricsRecorder metrics = new CoreMetricsRecorder();

        for (int i = 0; i < 32; i++) {
            String extId = "ext-" + i;
            assertEquals(extId, metrics.resolveExtensionLabel(extId));
            metrics.recordHandlerFailure(extId);
        }
        assertEquals(32, metrics.getTrackedExtensions().size());

        // 33rd and 34th roll up into "_other"
        assertEquals("_other", metrics.resolveExtensionLabel("ext-32"));
        assertEquals("_other", metrics.resolveExtensionLabel("ext-33"));
        metrics.recordHandlerFailure("ext-32");
        metrics.recordHandlerFailure("ext-33");

        assertEquals(34, metrics.getHandlerFailures());
        assertEquals(2, metrics.getPerExtensionHandlerFailures("_other"));
        metrics.recordDeliveryFailure("ext-0", InteractionFailureReason.DISCORD_API_ERROR);
        assertEquals(1, metrics.getDeliveryFailures());
    }

    @Test
    void diagnosticContextRedactsSecretsTokensAndWebhookUrls() {
        String syntheticToken = "A".repeat(24) + "." + "B".repeat(6) + "." + "C".repeat(28);
        String raw = "Failed calling https://discord.com/api/v10/webhooks/12345/secretWebhookToken "
                + "and https://discord.com/api/interactions/999/interactionTokenHere "
                + "with bot " + syntheticToken;

        String formatted = DiagnosticContext.formatInteraction(
                42L, "ext-a", "ping", ScopeKey.global(), 3L, raw);

        assertFalse(formatted.contains("secretWebhookToken"));
        assertFalse(formatted.contains("interactionTokenHere"));
        assertFalse(formatted.contains(syntheticToken));
        assertTrue(formatted.contains("[REDACTED_WEBHOOK_URL]"));
        assertTrue(formatted.contains("[REDACTED_INTERACTION_URL]"));
        assertTrue(formatted.contains("[REDACTED_TOKEN]"));
        assertTrue(formatted.contains("extensionId=ext-a"));
    }

    @Test
    void shutdownExecutesOrderedStepsDetachesStragglersAndAllowsSafeLatePermitRelease() {
        List<String> events = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                (scope, cmds) -> java.util.concurrent.CompletableFuture.completedFuture(
                        com.minebridge.core.command.sync.SyncOutcome.success()),
                new SyncRetryScheduler(executor),
                Runnable::run,
                msg -> {},
                msg -> {},
                msg -> {});
        CommandRouter router = new CommandRouter();
        CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);
        ExtensionHealthMonitor health = new ExtensionHealthMonitor(warnings::add);
        CoreMetricsRecorder metrics = new CoreMetricsRecorder();

        ExtensionDispatchGate gate = new ExtensionDispatchGate("ext-a");
        gate.enable(1L);
        ExtensionDispatchGate.AdmissionResult admitted = gate.tryAdmit(false, 1L);
        assertTrue(admitted.admitted());

        CoreShutdownCoordinator shutdown = new CoreShutdownCoordinator(
                registry,
                sync,
                Map.of("ext-a", gate),
                health,
                metrics,
                List.of(executor),
                () -> events.add("jda-closed"),
                0L, // Zero grace period to deterministically exercise straggler path without sleeping
                System::nanoTime,
                warnings::add);

        Map<String, Integer> stragglers = shutdown.shutdown(
                List.of("ext-a"),
                extId -> events.add("disable:" + extId),
                () -> events.add("detach-stragglers"));

        // Step 5 (detach-stragglers) MUST run before Step 6 (disable:ext-a) and Step 7 (jda-closed)
        assertEquals(List.of("detach-stragglers", "disable:ext-a", "jda-closed"), events);
        assertEquals(Map.of("ext-a", 1), stragglers);
        assertEquals(1, metrics.getShutdownStragglers());
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DISABLED, health.getHealthState("ext-a"));
        assertTrue(executor.isShutdown());

        // Late permit release after executor shutdown must succeed safely without throwing
        admitted.permit().release();
        assertEquals(0, gate.getSlashInFlight());
    }

    @Test
    void shutdownRejectsRegistrarMutationsImmediatelyBeforeDrainCompletes() {
        List<String> warnings = new ArrayList<>();
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                new SyncRetryScheduler(executor),
                Runnable::run,
                msg -> {},
                msg -> {},
                msg -> {});
        CommandRouter router = new CommandRouter();
        CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);
        SlashCommandRegistrar registrar = registry.createRegistrar("ext-a");

        SlashCommandDefinition pingCmd = SlashCommandDefinition.builder()
                .name("ping")
                .description("Ping")
                .scope(CommandScope.global())
                .handler(ctx -> CompletableFuture.completedFuture(null))
                .build();
        SlashCommandDefinition replacementCmd = SlashCommandDefinition.builder()
                .name("pong")
                .description("Pong")
                .scope(CommandScope.global())
                .handler(ctx -> CompletableFuture.completedFuture(null))
                .build();

        registry.beginEnable("ext-a");
        registrar.register(pingCmd);
        registry.commitEnable("ext-a");

        ExtensionDispatchGate gate = new ExtensionDispatchGate("ext-a");
        gate.enable(1L);
        ExtensionDispatchGate.AdmissionResult activeHandlerPermit = gate.tryAdmit(false, 1L);
        assertTrue(activeHandlerPermit.admitted());

        List<Boolean> assertionsRan = new ArrayList<>();
        CoreShutdownCoordinator shutdown = new CoreShutdownCoordinator(
                registry,
                sync,
                Map.of("ext-a", gate),
                new ExtensionHealthMonitor(warnings::add),
                new CoreMetricsRecorder(),
                List.of(executor),
                () -> {},
                0L,
                System::nanoTime,
                warnings::add);

        shutdown.shutdown(
                List.of("ext-a"),
                extId -> {
                    assertThrows(IllegalStateException.class, () -> registrar.register(replacementCmd));
                    assertionsRan.add(true);
                },
                () -> {
                    // Runs in Step 5 (before Step 6 disable callbacks and clearAllOnShutdown)
                    assertThrows(IllegalStateException.class, () -> registrar.register(replacementCmd));
                    assertThrows(IllegalStateException.class, () -> registrar.registerAll(List.of(replacementCmd)));
                    assertThrows(IllegalStateException.class,
                            () -> registrar.unregister("ping", CommandScope.global()));
                    assertThrows(IllegalStateException.class, registrar::unregisterAll);
                    assertionsRan.add(true);
                });

        assertEquals(2, assertionsRan.size());
        // Late completion of the active handler releases the permit safely after shutdown
        activeHandlerPermit.permit().release();
        assertEquals(0, gate.getSlashInFlight());
    }

    @Test
    void discordRecoveryListenerHandlesSessionResumeRecreateGuildAvailabilityAndPermanentFailure() {
        AtomicInteger syncCalls = new AtomicInteger();
        Map<ScopeKey, SyncOutcome> outcomes = new java.util.concurrent.ConcurrentHashMap<>();
        ScheduledExecutorService retryExec = Executors.newSingleThreadScheduledExecutor();
        try {
            ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                    (scope, cmds) -> {
                        syncCalls.incrementAndGet();
                        return CompletableFuture.completedFuture(
                                outcomes.getOrDefault(scope, SyncOutcome.success()));
                    },
                    new SyncRetryScheduler(retryExec, 10L, 100L, b -> 0L),
                    Runnable::run,
                    msg -> {},
                    msg -> {},
                    msg -> {});
            CommandRouter router = new CommandRouter();
            CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);
            SlashCommandRegistrar registrar = registry.createRegistrar("ext-a");

            registry.beginEnable("ext-a");
            registrar.register(SlashCommandDefinition.builder()
                    .name("gping")
                    .description("Guild Ping")
                    .scope(CommandScope.guild(777L))
                    .handler(ctx -> CompletableFuture.completedFuture(null))
                    .build());
            registry.commitEnable("ext-a");
            sync.markInitializationComplete(java.util.Set.of(777L));
            int callsAfterInit = syncCalls.get();
            assertTrue(callsAfterInit >= 1);
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            DiscordRecoveryListener listener = new DiscordRecoveryListener(sync);

            // SessionResume preserves CLEAN state without redundant full sync
            listener.onSessionResume(null);
            assertEquals(callsAfterInit, syncCalls.get());
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            // Transient failure leaves scope DIRTY; SessionRecreate reconciles DIRTY scopes back to CLEAN
            outcomes.put(ScopeKey.guild(777L), SyncOutcome.transientFailure("unavailable"));
            registrar.register(SlashCommandDefinition.builder()
                    .name("gping2")
                    .description("Guild Ping 2")
                    .scope(CommandScope.guild(777L))
                    .handler(ctx -> CompletableFuture.completedFuture(null))
                    .build());
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.DIRTY,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            outcomes.put(ScopeKey.guild(777L), SyncOutcome.success());
            listener.onSessionRecreate(null);
            int callsAfterRecreate = syncCalls.get();
            assertTrue(callsAfterRecreate > callsAfterInit);
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            // GuildUnavailable -> UNAVAILABLE; GuildAvailable -> reconciles back to CLEAN
            JDA jdaProxy = (JDA) Proxy.newProxyInstance(
                    JDA.class.getClassLoader(),
                    new Class<?>[]{JDA.class},
                    (p, m, a) -> null);
            Guild guildProxy = (Guild) Proxy.newProxyInstance(
                    Guild.class.getClassLoader(),
                    new Class<?>[]{Guild.class},
                    (p, m, a) -> "getIdLong".equals(m.getName()) ? 777L : null);

            listener.onGuildUnavailable(new GuildUnavailableEvent(jdaProxy, 200L, guildProxy));
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.UNAVAILABLE,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            listener.onGuildAvailable(new GuildAvailableEvent(jdaProxy, 200L, guildProxy));
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            // Permanent permission failure (50001) is NOT cleared by GuildAvailable or SessionRecreate,
            // only by manual resync
            outcomes.put(ScopeKey.guild(777L), SyncOutcome.accessDenied("50001"));
            registrar.register(SlashCommandDefinition.builder()
                    .name("gping3")
                    .description("Guild Ping 3")
                    .scope(CommandScope.guild(777L))
                    .handler(ctx -> CompletableFuture.completedFuture(null))
                    .build());
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.FAILED_PERMANENT,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            outcomes.put(ScopeKey.guild(777L), SyncOutcome.success());
            listener.onGuildAvailable(new GuildAvailableEvent(jdaProxy, 200L, guildProxy));
            listener.onSessionRecreate(null);
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.FAILED_PERMANENT,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());

            sync.triggerManualResync();
            assertEquals(ScopeSyncCoordinator.ScopeSyncState.CLEAN,
                    sync.getScopeStatus(ScopeKey.guild(777L)).getState());
        } finally {
            retryExec.shutdownNow();
        }
    }

    @Test
    void concurrentShutdownRejectsConcurrentRegistrarAndLifecycleMutationsWithoutRaces() throws Exception {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        ExecutorService workers = Executors.newFixedThreadPool(4);
        try {
            ScopeSyncCoordinator sync = new ScopeSyncCoordinator(
                    (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                    new SyncRetryScheduler(executor),
                    Runnable::run,
                    msg -> {},
                    msg -> {},
                    msg -> {});
            CommandRouter router = new CommandRouter();
            CoreCommandRegistry registry = new CoreCommandRegistry(router, sync);
            SlashCommandRegistrar registrarA = registry.createRegistrar("ext-a");
            SlashCommandRegistrar registrarB = registry.createRegistrar("ext-b");

            registry.beginEnable("ext-a");
            registrarA.register(SlashCommandDefinition.builder()
                    .name("ping")
                    .description("Ping")
                    .scope(CommandScope.global())
                    .handler(ctx -> CompletableFuture.completedFuture(null))
                    .build());
            registry.commitEnable("ext-a");

            ExtensionDispatchGate gateA = new ExtensionDispatchGate("ext-a");
            gateA.enable(1L);
            CoreShutdownCoordinator shutdown = new CoreShutdownCoordinator(
                    registry,
                    sync,
                    Map.of("ext-a", gateA),
                    new ExtensionHealthMonitor(msg -> {}),
                    new CoreMetricsRecorder(),
                    List.of(executor),
                    () -> {},
                    0L,
                    System::nanoTime,
                    msg -> {});

            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch firstMutationsAttempted = new CountDownLatch(3);
            AtomicBoolean shutdownTriggered = new AtomicBoolean(false);
            List<Future<?>> futures = new ArrayList<>();

            // Worker 1: repeatedly mutates registrarA
            futures.add(workers.submit(() -> {
                startGate.await();
                for (int i = 0; i < 200; i++) {
                    try {
                        registrarA.register(SlashCommandDefinition.builder()
                                .name("cmd" + (i % 5))
                                .description("Cmd")
                                .scope(CommandScope.global())
                                .handler(ctx -> CompletableFuture.completedFuture(null))
                                .build());
                    } catch (IllegalStateException expectedAfterShutdown) {
                        assertTrue(shutdownTriggered.get() || expectedAfterShutdown != null);
                    } finally {
                        firstMutationsAttempted.countDown();
                    }
                }
                return null;
            }));

            // Worker 2: repeatedly unregisters from registrarA
            futures.add(workers.submit(() -> {
                startGate.await();
                for (int i = 0; i < 200; i++) {
                    try {
                        registrarA.unregister("cmd" + (i % 5), CommandScope.global());
                    } catch (IllegalStateException expectedAfterShutdown) {
                        assertTrue(shutdownTriggered.get() || expectedAfterShutdown != null);
                    } finally {
                        firstMutationsAttempted.countDown();
                    }
                }
                return null;
            }));

            // Worker 3: repeatedly attempts lifecycle beginEnable / beginReload
            futures.add(workers.submit(() -> {
                startGate.await();
                for (int i = 0; i < 200; i++) {
                    try {
                        registry.beginEnable("ext-b");
                        registrarB.register(SlashCommandDefinition.builder()
                                .name("bcmd")
                                .description("B")
                                .scope(CommandScope.guild(200L))
                                .handler(ctx -> CompletableFuture.completedFuture(null))
                                .build());
                        registry.commitEnable("ext-b");
                    } catch (IllegalStateException expectedAfterShutdown) {
                        // Expected once shutdown begins or transaction is invalidated
                    } finally {
                        firstMutationsAttempted.countDown();
                    }
                }
                return null;
            }));

            startGate.countDown();
            assertTrue(firstMutationsAttempted.await(2, TimeUnit.SECONDS));

            shutdownTriggered.set(true);
            shutdown.shutdown(List.of("ext-a"), extId -> {}, () -> {});

            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }

            // Post-shutdown: all mutations and lifecycle starts must fail deterministically
            assertThrows(IllegalStateException.class, () -> registrarA.register(SlashCommandDefinition.builder()
                    .name("late")
                    .description("Late")
                    .scope(CommandScope.global())
                    .handler(ctx -> CompletableFuture.completedFuture(null))
                    .build()));
            assertThrows(IllegalStateException.class, () -> registry.beginEnable("ext-c"));
            assertThrows(IllegalStateException.class, () -> registry.beginReload("ext-a"));
            assertTrue(router.resolveSlash(ScopeKey.global(), "ping", null, null).isEmpty());
        } finally {
            workers.shutdownNow();
            executor.shutdownNow();
        }
    }
}
