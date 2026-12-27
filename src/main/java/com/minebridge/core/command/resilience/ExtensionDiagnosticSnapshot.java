package com.minebridge.core.command.resilience;

import com.minebridge.core.command.dispatch.ExtensionDispatchGate;

import java.util.List;
import java.util.Objects;

/**
 * Immutable point-in-time diagnostic snapshot for a single MineBridge extension.
 */
public record ExtensionDiagnosticSnapshot(
        String extensionId,
        String extensionVersion,
        ExtensionDispatchGate.LifecycleState lifecycleState,
        ExtensionHealthMonitor.ExtensionHealthState healthState,
        boolean apiCompatible,
        boolean dependencyResolved,
        List<String> requiredDependencies,
        List<String> optionalDependencies,
        List<String> warnings,
        List<String> errors,
        long generation,
        int commandCount,
        int componentCount,
        long handlerFailures,
        long handlerTimeouts,
        long deliveryFailures,
        long lifecycleFailures,
        long shutdownStragglers) {

    public ExtensionDiagnosticSnapshot {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        Objects.requireNonNull(extensionVersion, "extensionVersion must not be null");
        Objects.requireNonNull(lifecycleState, "lifecycleState must not be null");
        Objects.requireNonNull(healthState, "healthState must not be null");
        requiredDependencies = List.copyOf(requiredDependencies);
        optionalDependencies = List.copyOf(optionalDependencies);
        warnings = List.copyOf(warnings);
        errors = List.copyOf(errors);
    }
}
