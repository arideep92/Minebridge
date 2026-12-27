package com.minebridge.core.command.resilience;

import com.minebridge.core.command.component.CoreComponentRegistry;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.sync.CoreCommandRegistry;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Read-only centralized diagnostics service aggregating extension registration metadata,
 * cached dependency resolution results, health state, metrics, dispatch generation, and
 * committed command/component counts into immutable {@link ExtensionDiagnosticSnapshot}s.
 */
public final class ExtensionDiagnosticsService {

    private final ExtensionHealthMonitor healthMonitor;
    private final CoreMetricsRecorder metrics;
    private final CoreCommandRegistry commandRegistry;
    private final CoreComponentRegistry componentRegistry;
    private final Supplier<ExtensionDependencyResolver.ResolutionResult> resolutionSupplier;
    private final Function<String, ExtensionDispatchGate> gateLookup;
    private final Function<String, List<String>> runtimeErrorsLookup;

    public ExtensionDiagnosticsService(
            ExtensionHealthMonitor healthMonitor,
            CoreMetricsRecorder metrics,
            CoreCommandRegistry commandRegistry,
            CoreComponentRegistry componentRegistry,
            Supplier<ExtensionDependencyResolver.ResolutionResult> resolutionSupplier,
            Function<String, ExtensionDispatchGate> gateLookup,
            Function<String, List<String>> runtimeErrorsLookup) {
        this.healthMonitor = Objects.requireNonNull(healthMonitor, "healthMonitor must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.commandRegistry = Objects.requireNonNull(commandRegistry, "commandRegistry must not be null");
        this.componentRegistry = Objects.requireNonNull(componentRegistry, "componentRegistry must not be null");
        this.resolutionSupplier = Objects.requireNonNull(resolutionSupplier, "resolutionSupplier must not be null");
        this.gateLookup = Objects.requireNonNull(gateLookup, "gateLookup must not be null");
        this.runtimeErrorsLookup = Objects.requireNonNull(runtimeErrorsLookup, "runtimeErrorsLookup must not be null");
    }

    public Optional<ExtensionDiagnosticSnapshot> getSnapshot(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        ExtensionDependencyResolver.ResolutionResult resolution = resolutionSupplier.get();
        if (resolution == null) {
            return Optional.empty();
        }
        ExtensionDependencyResolver.ExtensionResolutionStatus status = resolution.statuses().get(extensionId);
        if (status == null) {
            return Optional.empty();
        }
        return Optional.of(buildSnapshot(status));
    }

    public List<ExtensionDiagnosticSnapshot> getAllSnapshots() {
        ExtensionDependencyResolver.ResolutionResult resolution = resolutionSupplier.get();
        if (resolution == null || resolution.statuses().isEmpty()) {
            return List.of();
        }
        List<ExtensionDiagnosticSnapshot> snapshots = new ArrayList<>(resolution.statuses().size());
        for (ExtensionDependencyResolver.ExtensionResolutionStatus status : resolution.statuses().values()) {
            snapshots.add(buildSnapshot(status));
        }
        return List.copyOf(snapshots);
    }

    private ExtensionDiagnosticSnapshot buildSnapshot(
            ExtensionDependencyResolver.ExtensionResolutionStatus status) {
        String extId = status.extensionId();
        ExtensionDispatchGate gate = gateLookup.apply(extId);
        ExtensionDispatchGate.LifecycleState lifecycleState =
                gate != null ? gate.getState() : ExtensionDispatchGate.LifecycleState.DISABLED;
        long generation = gate != null ? gate.getCurrentGeneration() : 0L;

        Set<String> combinedErrors = new LinkedHashSet<>(status.errors());
        List<String> runtimeErrors = runtimeErrorsLookup.apply(extId);
        if (runtimeErrors != null) {
            combinedErrors.addAll(runtimeErrors);
        }

        return new ExtensionDiagnosticSnapshot(
                extId,
                status.rawVersion(),
                lifecycleState,
                healthMonitor.getHealthState(extId),
                status.apiCompatible(),
                status.dependencyResolved(),
                status.requiredDependencies(),
                status.optionalDependencies(),
                status.warnings(),
                List.copyOf(combinedErrors),
                generation,
                commandRegistry.getCommittedCommandCount(extId),
                componentRegistry.getCommittedRouteCount(extId),
                metrics.getPerExtensionHandlerFailures(extId),
                metrics.getPerExtensionHandlerTimeouts(extId),
                metrics.getPerExtensionDeliveryFailures(extId),
                metrics.getPerExtensionLifecycleFailures(extId),
                metrics.getPerExtensionShutdownStragglers(extId)
        );
    }
}
