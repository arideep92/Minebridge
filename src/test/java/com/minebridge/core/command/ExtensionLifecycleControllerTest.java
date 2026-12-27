package com.minebridge.core.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.ExtensionLifecycleController.ExtensionInspection;
import com.minebridge.core.command.ExtensionLifecycleController.LifecycleOperationResult;
import com.minebridge.core.command.ExtensionLifecycleController.OperationStatus;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.resilience.ExtensionHealthMonitor;
import com.minebridge.core.command.sync.DiscordCommandSyncAdapter;
import com.minebridge.core.command.sync.SyncOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionLifecycleControllerTest {

    @TempDir
    Path tempDir;

    @Test
    void enablesDisablesReloadsAndInspectsSingleExtensionWithoutAffectingOthers() {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(100));
        AtomicInteger otherReloads = new AtomicInteger();
        AtomicInteger targetEnables = new AtomicInteger();
        AtomicInteger targetReloads = new AtomicInteger();
        AtomicInteger targetDisables = new AtomicInteger();

        subsystem.getBootstrap().register(
                desc("other", "1.0.0").build(),
                new SimpleExt(ctx -> {}, ctx -> otherReloads.incrementAndGet(), () -> {}),
                Set.of());
        subsystem.getBootstrap().register(
                desc("target", "1.2.0").build(),
                new SimpleExt(
                        ctx -> {
                            targetEnables.incrementAndGet();
                            ctx.getSlashCommands().register(cmd("tcmd"));
                        },
                        ctx -> targetReloads.incrementAndGet(),
                        targetDisables::incrementAndGet),
                Set.of(MineBridgeCapability.SLASH_COMMANDS));

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();

        // Already enabled -> INVALID_STATE
        assertEquals(OperationStatus.INVALID_STATE, controller.enable("target").status());

        // Single reload does not reload 'other'
        LifecycleOperationResult reloadRes = controller.reload("target");
        assertTrue(reloadRes.isSuccess());
        assertEquals(1, targetReloads.get());
        assertEquals(0, otherReloads.get());

        // Disable and verify state + repeated disable rejected
        LifecycleOperationResult disableRes = controller.disable("target", false);
        assertTrue(disableRes.isSuccess());
        assertEquals(1, targetDisables.get());
        assertEquals(OperationStatus.INVALID_STATE, controller.disable("target", false).status());
        assertEquals(OperationStatus.INVALID_STATE, controller.reload("target").status());

        ExtensionInspection disabledInfo = controller.inspect("target").orElseThrow();
        assertEquals(ExtensionDispatchGate.LifecycleState.DISABLED, disabledInfo.snapshot().lifecycleState());
        assertEquals(0, disabledInfo.snapshot().commandCount());

        // Re-enable works cleanly
        LifecycleOperationResult reEnableRes = controller.enable("target");
        assertTrue(reEnableRes.isSuccess());
        assertEquals(2, targetEnables.get());
        assertEquals(1, controller.inspect("target").orElseThrow().snapshot().commandCount());

        subsystem.shutdown(null);
    }

    @Test
    void retriesPreviouslyFailedExtensionAfterConditionIsFixed() {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(100));
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();

        subsystem.getBootstrap().register(
                desc("flaky", "1.0.0").build(),
                new SimpleExt(
                        ctx -> {
                            attempts.incrementAndGet();
                            ctx.getSlashCommands().register(cmd("flakycmd"));
                            if (shouldFail.get()) {
                                throw new IllegalStateException("transient failure");
                            }
                        },
                        ctx -> {},
                        () -> {}),
                Set.of(MineBridgeCapability.SLASH_COMMANDS));

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.FAILED,
                controller.inspect("flaky").orElseThrow().snapshot().healthState());
        assertEquals(0, controller.inspect("flaky").orElseThrow().snapshot().commandCount());
        assertEquals(OperationStatus.INVALID_STATE, controller.reload("flaky").status());

        shouldFail.set(false);
        LifecycleOperationResult retry = controller.enable("flaky");
        assertTrue(retry.isSuccess());
        assertEquals(2, attempts.get());
        assertEquals(ExtensionDispatchGate.LifecycleState.ENABLED,
                controller.inspect("flaky").orElseThrow().snapshot().lifecycleState());
        assertEquals(1, controller.inspect("flaky").orElseThrow().snapshot().commandCount());
        assertTrue(controller.inspect("flaky").orElseThrow().failureReason().isEmpty());

        subsystem.shutdown(null);
    }

    @Test
    void enforcesDependencyProtectionAndCascadeReverseOrder() {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(100));
        List<String> disableOrder = Collections.synchronizedList(new ArrayList<>());

        subsystem.getBootstrap().register(
                desc("base", "1.0.0").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, () -> disableOrder.add("base")),
                Set.of());
        subsystem.getBootstrap().register(
                desc("mid", "1.0.0").requiredDependency("base").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, () -> disableOrder.add("mid")),
                Set.of());
        subsystem.getBootstrap().register(
                desc("leaf", "1.0.0").requiredDependency("mid").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, () -> disableOrder.add("leaf")),
                Set.of());

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();

        LifecycleOperationResult blocked = controller.disable("base", false);
        assertEquals(OperationStatus.DEPENDENCY_CONFLICT, blocked.status());
        assertEquals(List.of("leaf", "mid"), blocked.activeDependents());
        assertTrue(disableOrder.isEmpty());

        LifecycleOperationResult cascaded = controller.disable("base", true);
        assertTrue(cascaded.isSuccess());
        assertEquals(List.of("leaf", "mid", "base"), disableOrder);
        assertEquals(List.of("leaf", "mid", "base"), cascaded.affectedExtensions());

        // Cannot enable leaf before mid/base are enabled
        LifecycleOperationResult earlyLeaf = controller.enable("leaf");
        assertEquals(OperationStatus.DEPENDENCY_UNAVAILABLE, earlyLeaf.status());

        assertTrue(controller.enable("base").isSuccess());
        assertTrue(controller.enable("mid").isSuccess());
        assertTrue(controller.enable("leaf").isSuccess());

        subsystem.shutdown(null);
    }

    @Test
    void cascadeStopsOnMiddleDisableFailureAndReportsPartialStateAccurately() {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(100));
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        subsystem.getBootstrap().register(
                desc("base", "1.0.0").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, () -> events.add("disable:base")),
                Set.of());
        subsystem.getBootstrap().register(
                desc("mid", "1.0.0").requiredDependency("base").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, () -> {
                    events.add("disable:mid");
                    throw new IllegalStateException("mid disable error");
                }),
                Set.of());
        subsystem.getBootstrap().register(
                desc("leaf", "1.0.0").requiredDependency("mid").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, () -> events.add("disable:leaf")),
                Set.of());

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();

        LifecycleOperationResult res = controller.disable("base", true);
        assertEquals(OperationStatus.PARTIAL_FAILURE, res.status());
        assertEquals(List.of("leaf"), res.affectedExtensions());
        assertEquals(List.of("mid"), res.failedExtensions());
        assertEquals(List.of("base"), res.remainingEnabledExtensions());
        assertEquals(ExtensionDispatchGate.LifecycleState.ENABLED,
                controller.inspect("base").orElseThrow().snapshot().lifecycleState());
        assertEquals(ExtensionDispatchGate.LifecycleState.DISABLED,
                controller.inspect("mid").orElseThrow().snapshot().lifecycleState());
        assertFalse(events.contains("disable:base"));

        subsystem.shutdown(null);
    }

    @Test
    void reloadFailurePreservesPreviousRegistrationsAndGeneration() {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(100));
        AtomicBoolean failReload = new AtomicBoolean(true);

        subsystem.getBootstrap().register(
                desc("app", "1.0.0").build(),
                new SimpleExt(
                        ctx -> ctx.getSlashCommands().register(cmd("orig")),
                        ctx -> {
                            ctx.getSlashCommands().register(cmd("replacement"));
                            if (failReload.get()) {
                                throw new RuntimeException("reload boom");
                            }
                        },
                        () -> {}),
                Set.of(MineBridgeCapability.SLASH_COMMANDS));

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();
        long initialGen = controller.inspect("app").orElseThrow().snapshot().generation();

        LifecycleOperationResult failed = controller.reload("app");
        assertEquals(OperationStatus.CALLBACK_FAILED, failed.status());
        ExtensionInspection afterFail = controller.inspect("app").orElseThrow();
        assertEquals(initialGen, afterFail.snapshot().generation());
        assertEquals(1, afterFail.snapshot().commandCount());
        assertEquals(ExtensionDispatchGate.LifecycleState.ENABLED, afterFail.snapshot().lifecycleState());

        subsystem.shutdown(null);
    }

    @Test
    void serializesConcurrentOperationsAndAbortsCleanlyOnShutdown() throws Exception {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(50));
        CountDownLatch inDisable = new CountDownLatch(1);
        CountDownLatch releaseDisable = new CountDownLatch(1);
        AtomicInteger disableCount = new AtomicInteger();

        subsystem.getBootstrap().register(
                desc("busy", "1.0.0").build(),
                new SimpleExt(
                        ctx -> {},
                        ctx -> {},
                        () -> {
                            disableCount.incrementAndGet();
                            inDisable.countDown();
                            try {
                                releaseDisable.await(2, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }),
                Set.of());

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<LifecycleOperationResult> disableFuture =
                    controller.disableAsync("busy", false, pool);
            assertTrue(inDisable.await(2, TimeUnit.SECONDS));

            // Reload while disable is in progress must be rejected cleanly
            LifecycleOperationResult racingReload = controller.reload("busy");
            assertEquals(OperationStatus.CONFLICTING_OPERATION, racingReload.status());

            releaseDisable.countDown();
            assertTrue(disableFuture.get(2, TimeUnit.SECONDS).isSuccess());
            assertEquals(1, disableCount.get());

            // Shutdown takes precedence over subsequent operations
            subsystem.shutdown(null);
            assertEquals(OperationStatus.SHUTDOWN_IN_PROGRESS, controller.enable("busy").status());
            assertEquals(OperationStatus.SHUTDOWN_IN_PROGRESS, controller.reload("busy").status());
            assertEquals(OperationStatus.SHUTDOWN_IN_PROGRESS, controller.disable("busy", false).status());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shutdownDuringAsyncDrainPreventsDoubleDisableCallback() throws Exception {
        CommandSubsystem subsystem = newSubsystem(TimeUnit.MILLISECONDS.toNanos(250));
        AtomicInteger disableCalls = new AtomicInteger();

        subsystem.getBootstrap().register(
                desc("slow", "1.0.0").build(),
                new SimpleExt(ctx -> {}, ctx -> {}, disableCalls::incrementAndGet),
                Set.of());

        subsystem.enableExtensions();
        ExtensionLifecycleController controller = subsystem.getLifecycleController();

        // Hold an in-flight dispatch permit to keep drain waiting briefly
        ExtensionDispatchGate gate = subsystem.getGateIfManaged("slow");
        ExtensionDispatchGate.AdmissionResult admitted = gate.tryAdmit(false, gate.getCurrentGeneration());
        assertTrue(admitted.admitted());

        CompletableFuture<LifecycleOperationResult> asyncDisable =
                controller.disableAsync("slow", false, Runnable::run);

        // Begin shutdown while drain is active, then release permit
        subsystem.shutdown(null);
        admitted.permit().release();

        LifecycleOperationResult res = asyncDisable.get(2, TimeUnit.SECONDS);
        assertEquals(OperationStatus.SHUTDOWN_IN_PROGRESS, res.status());
        assertEquals(1, disableCalls.get());
    }

    private CommandSubsystem newSubsystem(long graceNanos) {
        DiscordCommandSyncAdapter noopSync = (scope, commands) ->
                CompletableFuture.completedFuture(SyncOutcome.success());
        return new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.BOT,
                tempDir,
                Logger.getLogger("ControllerTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                noopSync,
                graceNanos,
                System::nanoTime);
    }

    private static ExtensionDescriptor.Builder desc(String id, String version) {
        return ExtensionDescriptor.builder()
                .id(id)
                .name(id)
                .version(version)
                .minimumApiVersion(new ApiVersion(1, 1, 0));
    }

    private static SlashCommandDefinition cmd(String name) {
        return SlashCommandDefinition.builder()
                .name(name)
                .description("Test command " + name)
                .handler(ctx -> CompletableFuture.completedFuture(null))
                .build();
    }

    private record SimpleExt(
            java.util.function.Consumer<MineBridgeExtensionContext> onEnable,
            java.util.function.Consumer<MineBridgeExtensionContext> onReload,
            Runnable onDisable) implements MineBridgeExtension {

        @Override
        public void onExtensionEnable(MineBridgeExtensionContext context) {
            onEnable.accept(context);
        }

        @Override
        public void onExtensionReload(MineBridgeExtensionContext context) {
            onReload.accept(context);
        }

        @Override
        public void onExtensionDisable() {
            onDisable.run();
        }
    }
}
