package com.minebridge;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.core.command.sync.SyncOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproduces Paper's exact dependency-ordered startup sequence:
 * 1. Core and LinkedPlayer execute onLoad() (bootstrap registration).
 * 2. Core executes onEnable() and schedules deferred extension activation.
 * 3. Optional auth providers (floodgate, AuthMe, nLogin, OpeNLogin, LibreLogin, LoginSecurity)
 *    and LinkedPlayer execute onEnable().
 * 4. The deferred tick-1 barrier fires and Core activates LinkedPlayer exactly once.
 */
class StartupOrderingRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    void deferredActivationWaitsForOptionalProvidersAndRunsExactlyOnce() {
        CommandSubsystem subsystem = newSubsystem();
        AtomicBoolean floodgateEnabled = new AtomicBoolean(false);
        AtomicBoolean authMeEnabled = new AtomicBoolean(false);
        AtomicBoolean linkedPlayerOnEnableDone = new AtomicBoolean(false);
        AtomicInteger extensionEnableCalls = new AtomicInteger(0);
        AtomicBoolean providersReadyAtActivation = new AtomicBoolean(false);

        // Stage 1: onLoad() registration (before any plugin onEnable).
        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("linkedplayer")
                        .name("MineBridge LinkedPlayer")
                        .version("1.1.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        extensionEnableCalls.incrementAndGet();
                        providersReadyAtActivation.set(
                                floodgateEnabled.get()
                                        && authMeEnabled.get()
                                        && linkedPlayerOnEnableDone.get());
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {
                    }

                    @Override
                    public void onExtensionDisable() {
                    }
                },
                Set.of());

        // Stage 2: Core onEnable() completes before softdepend providers and LinkedPlayer enable.
        assertEquals(0, extensionEnableCalls.get());
        assertFalse(floodgateEnabled.get());
        assertFalse(authMeEnabled.get());

        // Stage 3: Paper enables optional providers and LinkedPlayer.
        floodgateEnabled.set(true);
        authMeEnabled.set(true);
        linkedPlayerOnEnableDone.set(true);

        // Stage 4: Tick-1 readiness barrier fires.
        subsystem.enableExtensions();
        assertEquals(1, extensionEnableCalls.get());
        assertTrue(providersReadyAtActivation.get());

        // Idempotency: invoking enableExtensions() again MUST NOT double-activate.
        subsystem.enableExtensions();
        assertEquals(1, extensionEnableCalls.get());

        subsystem.shutdown(null);
    }

    @Test
    void enableExtensionsIsSkippedAfterShutdown() {
        CommandSubsystem subsystem = newSubsystem();
        AtomicInteger enableCalls = new AtomicInteger(0);

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("late-ext")
                        .name("LateExt")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        enableCalls.incrementAndGet();
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {
                    }

                    @Override
                    public void onExtensionDisable() {
                    }
                },
                Set.of());

        subsystem.shutdown(null);
        subsystem.enableExtensions();
        assertEquals(0, enableCalls.get());
    }

    @Test
    void reloadRejectsDisabledExtensionWithoutReactivating() {
        CommandSubsystem subsystem = newSubsystem();
        AtomicInteger enableCalls = new AtomicInteger(0);
        AtomicInteger reloadCalls = new AtomicInteger(0);

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("linkedplayer")
                        .name("MineBridge LinkedPlayer")
                        .version("1.1.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        enableCalls.incrementAndGet();
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {
                        reloadCalls.incrementAndGet();
                    }

                    @Override
                    public void onExtensionDisable() {
                    }
                },
                Set.of());

        subsystem.enableExtensions();
        assertEquals(1, enableCalls.get());

        var disableRes = subsystem.getLifecycleController().disable("linkedplayer", false);
        assertTrue(disableRes.isSuccess());

        var reloadRes = subsystem.getLifecycleController().reload("linkedplayer");
        assertFalse(reloadRes.isSuccess());
        assertEquals(0, reloadCalls.get());
        assertEquals(1, enableCalls.get());
        assertEquals(List.of(), subsystem.reloadExtensionsWithFailures());
        assertEquals(0, reloadCalls.get());

        subsystem.shutdown(null);
    }

    private CommandSubsystem newSubsystem() {
        return new CommandSubsystem(
                "1.7.0",
                () -> IntegrationMode.BOT,
                tempDir,
                Logger.getLogger("StartupOrderingTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, commands) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                TimeUnit.MILLISECONDS.toNanos(50),
                System::nanoTime);
    }
}
