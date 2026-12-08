package com.minebridge.core.command.resilience;

import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.core.command.dispatch.CommandRouter;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.sync.CoreCommandRegistry;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.sync.ScopeSyncCoordinator;
import com.minebridge.core.command.sync.SyncRetryScheduler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
