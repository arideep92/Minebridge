package com.minebridge.core.command.resilience;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.sync.DiscordCommandSyncAdapter;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.sync.SyncOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionDiagnosticsAndLifecycleTest {

    @TempDir
    Path tempDir;

    @Test
    void enablesInDependencyOrderAndShutsDownInReverseOrderWithDiagnostics() {
        CommandSubsystem subsystem = newSubsystem();
        List<String> events = new ArrayList<>();

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("dependent-ext")
                        .name("Dependent")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .requiredDependency("base-ext", ">=1.0.0 <2.0.0")
                        .optionalDependency("missing-opt")
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        events.add("enable:dependent-ext");
                        context.getSlashCommands().register(
                                SlashCommandDefinition.builder()
                                        .name("depcmd")
                                        .description("Dependent command")
                                        .handler(ctx -> CompletableFuture.completedFuture(null))
                                        .build());
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {}

                    @Override
                    public void onExtensionDisable() {
                        events.add("disable:dependent-ext");
                    }
                },
                Set.of(MineBridgeCapability.SLASH_COMMANDS));

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("base-ext")
                        .name("Base")
                        .version("1.2.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        events.add("enable:base-ext");
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {}

                    @Override
                    public void onExtensionDisable() {
                        events.add("disable:base-ext");
                    }
                },
                Set.of());

        subsystem.enableExtensions();
        assertEquals(List.of("enable:base-ext", "enable:dependent-ext"), events);

        ExtensionDiagnosticsService diagnostics = subsystem.getDiagnosticsService();
        List<ExtensionDiagnosticSnapshot> all = diagnostics.getAllSnapshots();
        assertEquals(2, all.size());
        assertThrows(UnsupportedOperationException.class, () -> all.add(all.get(0)));

        ExtensionDiagnosticSnapshot depSnap = diagnostics.getSnapshot("dependent-ext").orElseThrow();
        assertEquals(ExtensionDispatchGate.LifecycleState.ENABLED, depSnap.lifecycleState());
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.HEALTHY, depSnap.healthState());
        assertTrue(depSnap.apiCompatible());
        assertTrue(depSnap.dependencyResolved());
        assertEquals(List.of("base-ext"), depSnap.requiredDependencies());
        assertEquals(List.of("missing-opt"), depSnap.optionalDependencies());
        assertEquals(1, depSnap.warnings().size());
        assertTrue(depSnap.errors().isEmpty());
        assertEquals(1, depSnap.commandCount());
        assertEquals(0, depSnap.componentCount());
        assertTrue(depSnap.generation() > 0);

        subsystem.shutdown(null);
        assertEquals(
                List.of("enable:base-ext", "enable:dependent-ext", "disable:dependent-ext", "disable:base-ext"),
                events);

        ExtensionDiagnosticSnapshot afterShutdown = diagnostics.getSnapshot("dependent-ext").orElseThrow();
        assertEquals(ExtensionDispatchGate.LifecycleState.DISABLED, afterShutdown.lifecycleState());
        assertEquals(0, afterShutdown.commandCount());
    }

    @Test
    void transitiveEnableFailureBlocksDependentAndIsReportedInDiagnostics() {
        CommandSubsystem subsystem = newSubsystem();
        List<String> events = new ArrayList<>();

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("failing-base")
                        .name("FailingBase")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        events.add("enable:failing-base");
                        throw new IllegalStateException("boom");
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {}

                    @Override
                    public void onExtensionDisable() {
                        events.add("disable:failing-base");
                    }
                },
                Set.of());

        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("blocked-child")
                        .name("BlockedChild")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .requiredDependency("failing-base")
                        .build(),
                new MineBridgeExtension() {
                    @Override
                    public void onExtensionEnable(MineBridgeExtensionContext context) {
                        events.add("enable:blocked-child");
                    }

                    @Override
                    public void onExtensionReload(MineBridgeExtensionContext context) {}

                    @Override
                    public void onExtensionDisable() {
                        events.add("disable:blocked-child");
                    }
                },
                Set.of());

        subsystem.enableExtensions();
        assertEquals(List.of("enable:failing-base"), events);

        ExtensionDiagnosticsService diagnostics = subsystem.getDiagnosticsService();
        ExtensionDiagnosticSnapshot baseSnap = diagnostics.getSnapshot("failing-base").orElseThrow();
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.FAILED, baseSnap.healthState());
        assertEquals(ExtensionDispatchGate.LifecycleState.DISABLED, baseSnap.lifecycleState());
        assertFalse(baseSnap.errors().isEmpty());
        assertEquals(1L, baseSnap.lifecycleFailures());

        ExtensionDiagnosticSnapshot childSnap = diagnostics.getSnapshot("blocked-child").orElseThrow();
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.FAILED, childSnap.healthState());
        assertEquals(ExtensionDispatchGate.LifecycleState.DISABLED, childSnap.lifecycleState());
        assertTrue(childSnap.errors().stream().anyMatch(e -> e.contains("failing-base")));
        assertEquals(1L, childSnap.lifecycleFailures());

        subsystem.shutdown(null);
    }

    private CommandSubsystem newSubsystem() {
        DiscordCommandSyncAdapter noopSync = (scope, commands) ->
                CompletableFuture.completedFuture(SyncOutcome.success());
        return new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.BOT,
                tempDir,
                Logger.getLogger("MineBridgeTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                noopSync,
                TimeUnit.MILLISECONDS.toNanos(100),
                System::nanoTime);
    }
}
