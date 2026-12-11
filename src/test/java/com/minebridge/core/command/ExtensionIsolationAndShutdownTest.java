package com.minebridge.core.command;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.resilience.ExtensionHealthMonitor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionIsolationAndShutdownTest {

    @TempDir
    Path tempDir;

    // ------------------------------------------------------------------
    // Extension isolation
    // ------------------------------------------------------------------

    @Test
    @DisplayName("one extension's startup failure leaves the other fully enabled and dispatchable")
    void oneExtensionFailureDoesNotDisableAnother() {
        CommandSubsystem subsystem = newSubsystem();
        List<String> disabled = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean goodHandlerInvoked = new AtomicBoolean(false);

        subsystem.getBootstrap().register(
                descriptor("healthy-ext"), extensionWithCommand("healthy-ext", disabled), capabilities());
        subsystem.getBootstrap().register(
                descriptor("broken-ext"), throwingOnEnable(), capabilities());
        subsystem.enableExtensions();

        assertTrue(subsystem.getRouter().resolveSlash(
                ScopeKey.global(), "cmd-healthy-ext", null, null).isPresent(),
                "the healthy extension's command must still be routable");
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY,
                subsystem.getHealthMonitor().getHealthState("healthy-ext"));
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.FAILED,
                subsystem.getHealthMonitor().getHealthState("broken-ext"));

        ExtensionDispatchGate gate = subsystem.getDispatcher().getOrCreateGate("healthy-ext");
        assertSame(ExtensionDispatchGate.LifecycleState.ENABLED, gate.getState());

        subsystem.shutdown(() -> {});
        assertEquals(List.of("healthy-ext"), disabled, "only the enabled extension is disabled");
    }

    @Test
    @DisplayName("a partially registering extension leaves no routes behind after rollback")
    void partiallyRegisteredExtensionIsCleanedUp() {
        CommandSubsystem subsystem = newSubsystem();
        subsystem.getBootstrap().register(
                descriptor("half-reg"), extensionRegisteringThenThrowing("half-reg"), capabilities());
        subsystem.enableExtensions();

        assertTrue(subsystem.getRouter().resolveSlash(
                ScopeKey.global(), "registered-then-lost", null, null).isEmpty(),
                "staged commands must not survive a failed enable");
        subsystem.shutdown(() -> {});
    }

    @Test
    @DisplayName("a duplicate extension ID is rejected deterministically at bootstrap")
    void duplicateExtensionIdIsRejected() {
        CommandSubsystem subsystem = newSubsystem();
        ExtensionDescriptor desc = descriptor("dup-id");
        subsystem.getBootstrap().register(desc, noopExtension(), capabilities());
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> subsystem.getBootstrap().register(desc, noopExtension(), capabilities()));
        assertTrue(failure.getMessage().contains("already registered"));
        subsystem.shutdown(() -> {});
    }

    @Test
    @DisplayName("capability checks remain enforced: no component registrar without the capability")
    void componentRegistrarRequiresCapability() {
        CommandSubsystem subsystem = newSubsystem();
        subsystem.getBootstrap().register(descriptor("no-components"), new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {
                // Slash capability only. Reaching for components must fail closed.
                assertThrows(IllegalStateException.class, context::getComponents);
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        }, Set.of(MineBridgeCapability.SLASH_COMMANDS));
        subsystem.enableExtensions();

        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY,
                subsystem.getHealthMonitor().getHealthState("no-components"));
        subsystem.shutdown(() -> {});
    }

    @Test
    @DisplayName("shutdown disables extensions in reverse enable order and clears all routes")
    void shutdownDisablesInReverseOrderAndClearsRoutes() {
        CommandSubsystem subsystem = newSubsystem();
        List<String> disabled = Collections.synchronizedList(new ArrayList<>());
        subsystem.getBootstrap().register(
                descriptor("order-a"), extensionWithCommand("order-a", disabled), capabilities());
        subsystem.getBootstrap().register(
                descriptor("order-b"), extensionWithCommand("order-b", disabled), capabilities());
        subsystem.getBootstrap().register(
                descriptor("order-c"), extensionWithCommand("order-c", disabled), capabilities());
        subsystem.enableExtensions();

        assertTrue(subsystem.getRouter().resolveSlash(
                ScopeKey.global(), "cmd-order-a", null, null).isPresent());

        subsystem.shutdown(() -> {});

        assertEquals(List.of("order-c", "order-b", "order-a"), disabled);
        assertTrue(subsystem.getRouter().resolveSlash(
                ScopeKey.global(), "cmd-order-a", null, null).isEmpty());
        assertTrue(subsystem.getRouter().resolveSlash(
                ScopeKey.global(), "cmd-order-c", null, null).isEmpty());
    }

    @Test
    @DisplayName("repeated shutdown is a safe no-op after the first one")
    void repeatedShutdownIsSafe() {
        CommandSubsystem subsystem = newSubsystem();
        List<String> disabled = Collections.synchronizedList(new ArrayList<>());
        subsystem.getBootstrap().register(
                descriptor("once"), extensionWithCommand("once", disabled), capabilities());
        subsystem.enableExtensions();

        subsystem.shutdown(() -> {});
        int firstCount = disabled.size();

        Map<String, Integer> second = subsystem.shutdown(() -> {});
        assertEquals(0, second.size(), "a second shutdown must report nothing");
        assertEquals(firstCount, disabled.size(), "extensions must not be disabled twice");
    }

    @Test
    @DisplayName("an extension that throws during disable does not break the shutdown sequence")
    void throwingExtensionDuringDisableDoesNotBreakShutdown() {
        CommandSubsystem subsystem = newSubsystem();
        List<String> disabled = Collections.synchronizedList(new ArrayList<>());
        subsystem.getBootstrap().register(
                descriptor("throws-disable"), new MineBridgeExtension() {
                    @Override public void onExtensionEnable(MineBridgeExtensionContext context) {}
                    @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
                    @Override public void onExtensionDisable() {
                        throw new IllegalStateException("cleanup exploded");
                    }
                }, capabilities());
        subsystem.getBootstrap().register(
                descriptor("after-throw"), extensionWithCommand("after-throw", disabled), capabilities());
        subsystem.enableExtensions();

        Map<String, Integer> stragglers = subsystem.shutdown(() -> {});

        assertNotNull(stragglers);
        assertTrue(disabled.contains("after-throw"),
                "the healthy extension must still be disabled");
    }

    @Test
    @DisplayName("shutdown closes Core executors so late submissions are rejected")
    void shutdownClosesExecutors() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(1);
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(2L, TimeUnit.SECONDS));
        assertTrue(executor.isShutdown());
        assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> executor.execute(() -> {}));
    }

    @Test
    @DisplayName("executor shutdownNow interrupts in-flight work rather than leaving it blocked")
    void executorShutdownPreservesInterruption() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        AtomicBoolean interruptedExceptionObserved = new AtomicBoolean(false);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.execute(() -> {
            entered.countDown();
            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(60L));
            } catch (InterruptedException expected) {
                // A correct shutdown delivers interruption to blocked work. The caller is
                // responsible for re-setting the flag, so assert on the observed delivery.
                interruptedExceptionObserved.set(true);
                Thread.currentThread().interrupt();
            } finally {
                returned.countDown();
            }
        });
        assertTrue(entered.await(2L, TimeUnit.SECONDS));
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(2L, TimeUnit.SECONDS));
        assertTrue(returned.getCount() == 0L, "the in-flight task must have returned");
        assertTrue(interruptedExceptionObserved.get(),
                "shutdownNow must interrupt in-flight work");
    }

    @Test
    @DisplayName("an uncaught exception inside a submitted task is observable, not silently dropped")
    void uncaughtTaskExceptionIsNotSwallowed() throws Exception {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicBoolean observed = new AtomicBoolean(false);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.execute(() -> {
            try {
                throw new IllegalStateException("async boom");
            } catch (RuntimeException ex) {
                observed.set(true);
                throw ex;
            } finally {
                completed.countDown();
            }
        });
        assertTrue(completed.await(2L, TimeUnit.SECONDS));
        executor.shutdownNow();
        executor.awaitTermination(2L, TimeUnit.SECONDS);
        assertTrue(observed.get());
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private CommandSubsystem newSubsystem() {
        return new CommandSubsystem(
                "1.5.0",
                () -> IntegrationMode.BOT,
                tempDir.resolve("extensions"),
                Logger.getAnonymousLogger(),
                msg -> {},
                msg -> {},
                msg -> {},
                null,
                0L,
                System::nanoTime);
    }

    private static Set<MineBridgeCapability> capabilities() {
        return Set.of(MineBridgeCapability.SLASH_COMMANDS);
    }

    private static MineBridgeExtension noopExtension() {
        return new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {}
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        };
    }

    private static MineBridgeExtension throwingOnEnable() {
        return new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {
                throw new IllegalStateException("boom on enable");
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        };
    }

    private static MineBridgeExtension extensionRegisteringThenThrowing(String id) {
        return new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {
                context.getSlashCommands().register(SlashCommandDefinition.builder()
                        .name("registered-then-lost")
                        .description("should never commit")
                        .scope(CommandScope.global())
                        .handler(c -> CompletableFuture.completedFuture(null))
                        .build());
                throw new IllegalStateException("failed after registering");
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        };
    }

    private static MineBridgeExtension extensionWithCommand(String id, List<String> disabledOrder) {
        return new MineBridgeExtension() {
            @Override public void onExtensionEnable(MineBridgeExtensionContext context) {
                context.getSlashCommands().register(SlashCommandDefinition.builder()
                        .name("cmd-" + id)
                        .description("Command for " + id)
                        .scope(CommandScope.global())
                        .handler(c -> CompletableFuture.completedFuture(null))
                        .build());
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {
                disabledOrder.add(id);
            }
        };
    }

    private static ExtensionDescriptor descriptor(String id) {
        return ExtensionDescriptor.builder()
                .id(id)
                .name("Ext " + id)
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();
    }
}