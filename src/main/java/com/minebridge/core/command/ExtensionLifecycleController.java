package com.minebridge.core.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.extension.ExtensionDependency;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.resilience.ExtensionDependencyResolver;
import com.minebridge.core.command.resilience.ExtensionDiagnosticSnapshot;
import com.minebridge.core.command.resilience.ExtensionHealthMonitor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Centralized lifecycle controller for individual MineBridge-managed extensions.
 *
 * <p>Coordinates {@link ExtensionDependencyResolver}, {@link CommandSubsystem} registries,
 * {@link ExtensionDispatchGate}, {@link ExtensionHealthMonitor}, and
 * {@link com.minebridge.core.command.resilience.ExtensionDiagnosticsService} without
 * introducing a competing lifecycle state machine.
 */
public final class ExtensionLifecycleController {

    public enum OperationType {
        ENABLE,
        DISABLE,
        RELOAD
    }

    public enum OperationStatus {
        SUCCESS,
        NOT_FOUND,
        INVALID_STATE,
        API_INCOMPATIBLE,
        DEPENDENCY_CONFLICT,
        DEPENDENCY_UNAVAILABLE,
        CONFLICTING_OPERATION,
        SHUTDOWN_IN_PROGRESS,
        CALLBACK_FAILED,
        PARTIAL_FAILURE
    }

    public record LifecycleOperationResult(
            OperationType operation,
            OperationStatus status,
            String targetExtensionId,
            List<String> affectedExtensions,
            List<String> failedExtensions,
            List<String> remainingEnabledExtensions,
            List<String> activeDependents,
            String message) {

        public LifecycleOperationResult {
            Objects.requireNonNull(operation, "operation must not be null");
            Objects.requireNonNull(status, "status must not be null");
            Objects.requireNonNull(targetExtensionId, "targetExtensionId must not be null");
            affectedExtensions = List.copyOf(affectedExtensions);
            failedExtensions = List.copyOf(failedExtensions);
            remainingEnabledExtensions = List.copyOf(remainingEnabledExtensions);
            activeDependents = List.copyOf(activeDependents);
            Objects.requireNonNull(message, "message must not be null");
        }

        public boolean isSuccess() {
            return status == OperationStatus.SUCCESS;
        }
    }

    public record ExtensionSummary(
            String extensionId,
            String name,
            String version,
            ExtensionDispatchGate.LifecycleState lifecycleState,
            ExtensionHealthMonitor.ExtensionHealthState healthState,
            boolean dependenciesSatisfied) {
    }

    public record ExtensionInspection(
            ExtensionDiagnosticSnapshot snapshot,
            String name,
            ApiVersion minimumApiVersion,
            Optional<ApiVersion> maximumApiVersion,
            List<String> activeDependents,
            Optional<OperationType> lastOperation,
            Optional<String> failureReason) {

        public ExtensionInspection {
            Objects.requireNonNull(snapshot, "snapshot must not be null");
            Objects.requireNonNull(name, "name must not be null");
            Objects.requireNonNull(minimumApiVersion, "minimumApiVersion must not be null");
            Objects.requireNonNull(maximumApiVersion, "maximumApiVersion must not be null");
            activeDependents = List.copyOf(activeDependents);
            Objects.requireNonNull(lastOperation, "lastOperation must not be null");
            Objects.requireNonNull(failureReason, "failureReason must not be null");
        }
    }

    public record ExtensionDiagnosis(
            ExtensionDiagnosticSnapshot snapshot,
            List<String> activeDependents,
            Optional<OperationType> lastOperation) {

        public ExtensionDiagnosis {
            Objects.requireNonNull(snapshot, "snapshot must not be null");
            activeDependents = List.copyOf(activeDependents);
            Objects.requireNonNull(lastOperation, "lastOperation must not be null");
        }
    }

    private final CommandSubsystem subsystem;
    private final Object lifecycleLock = new Object();
    private final Set<String> inProgressExtensions = new LinkedHashSet<>();
    private final Map<String, OperationType> lastOperationByExt = new ConcurrentHashMap<>();

    ExtensionLifecycleController(CommandSubsystem subsystem) {
        this.subsystem = Objects.requireNonNull(subsystem, "subsystem must not be null");
    }

    public List<ExtensionSummary> list() {
        Map<String, ExtensionDescriptor> descriptors = descriptorMap();
        List<ExtensionDiagnosticSnapshot> snapshots = subsystem.getDiagnosticsService().getAllSnapshots();
        if (snapshots.isEmpty() && !descriptors.isEmpty()) {
            subsystem.refreshResolutionSnapshot();
            snapshots = subsystem.getDiagnosticsService().getAllSnapshots();
        }
        List<ExtensionSummary> summaries = new ArrayList<>(snapshots.size());
        for (ExtensionDiagnosticSnapshot snap : snapshots) {
            ExtensionDescriptor desc = descriptors.get(snap.extensionId());
            String name = desc != null ? desc.getName() : snap.extensionId();
            summaries.add(new ExtensionSummary(
                    snap.extensionId(),
                    name,
                    snap.extensionVersion(),
                    snap.lifecycleState(),
                    snap.healthState(),
                    snap.dependencyResolved()));
        }
        return List.copyOf(summaries);
    }

    public Optional<ExtensionInspection> inspect(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        ExtensionDescriptor desc = descriptorMap().get(extensionId);
        Optional<ExtensionDiagnosticSnapshot> snapOpt = subsystem.getDiagnosticsService().getSnapshot(extensionId);
        if (desc == null || snapOpt.isEmpty()) {
            return Optional.empty();
        }
        ExtensionDiagnosticSnapshot snap = snapOpt.get();
        List<String> activeDependents = findActiveTransitiveDependentsReverseOrder(extensionId);
        Optional<String> failureReason = snap.errors().isEmpty()
                ? Optional.empty()
                : Optional.of(snap.errors().get(0));
        return Optional.of(new ExtensionInspection(
                snap,
                desc.getName(),
                desc.getMinimumApiVersion(),
                desc.getMaximumApiVersion(),
                activeDependents,
                Optional.ofNullable(lastOperationByExt.get(extensionId)),
                failureReason));
    }

    public Optional<ExtensionDiagnosis> diagnose(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        Optional<ExtensionDiagnosticSnapshot> snapOpt = subsystem.getDiagnosticsService().getSnapshot(extensionId);
        if (snapOpt.isEmpty()) {
            return Optional.empty();
        }
        List<String> activeDependents = findActiveTransitiveDependentsReverseOrder(extensionId);
        return Optional.of(new ExtensionDiagnosis(
                snapOpt.get(),
                activeDependents,
                Optional.ofNullable(lastOperationByExt.get(extensionId))));
    }

    public LifecycleOperationResult enable(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        MineBridgeBootstrap.Registration reg;
        synchronized (lifecycleLock) {
            if (subsystem.isShutdownStarted()) {
                return result(OperationType.ENABLE, OperationStatus.SHUTDOWN_IN_PROGRESS, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Cannot enable '" + extensionId + "': MineBridge is shutting down.");
            }
            reg = subsystem.findRegistration(extensionId);
            if (reg == null) {
                return result(OperationType.ENABLE, OperationStatus.NOT_FOUND, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Unknown extension '" + extensionId + "'.");
            }
            if (inProgressExtensions.contains(extensionId)) {
                return result(OperationType.ENABLE, OperationStatus.CONFLICTING_OPERATION, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Another lifecycle operation is already in progress for '" + extensionId + "'.");
            }
            if (subsystem.isExtensionEnabled(extensionId)) {
                return result(OperationType.ENABLE, OperationStatus.INVALID_STATE, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Extension '" + extensionId + "' is already enabled.");
            }

            ExtensionDependencyResolver.ResolutionResult resolution = subsystem.refreshResolutionSnapshot();
            ExtensionDependencyResolver.ExtensionResolutionStatus status = resolution.statuses().get(extensionId);
            if (status == null || !status.apiCompatible() || status.parsedVersion().isEmpty()) {
                String reason = status != null && !status.errors().isEmpty()
                        ? String.join("; ", status.errors())
                        : "Incompatible API version or malformed extension version.";
                return result(OperationType.ENABLE, OperationStatus.API_INCOMPATIBLE, extensionId,
                        List.of(), List.of(extensionId), List.of(), List.of(),
                        "Cannot enable '" + extensionId + "': " + reason);
            }
            if (!status.dependencyResolved()) {
                String reason = !status.errors().isEmpty()
                        ? String.join("; ", status.errors())
                        : "Unresolved dependency requirements.";
                return result(OperationType.ENABLE, OperationStatus.DEPENDENCY_UNAVAILABLE, extensionId,
                        List.of(), List.of(extensionId), List.of(), List.of(),
                        "Cannot enable '" + extensionId + "': " + reason);
            }
            for (ExtensionDependency dep : reg.getDescriptor().getDependencies()) {
                if (dep.isRequired() && !subsystem.isExtensionEnabled(dep.extensionId())) {
                    return result(OperationType.ENABLE, OperationStatus.DEPENDENCY_UNAVAILABLE, extensionId,
                            List.of(), List.of(extensionId), List.of(), List.of(),
                            "Cannot enable '" + extensionId + "': required dependency '"
                                    + dep.extensionId() + "' is not currently enabled.");
                }
            }

            inProgressExtensions.add(extensionId);
        }

        try {
            if (subsystem.isShutdownStarted()) {
                return result(OperationType.ENABLE, OperationStatus.SHUTDOWN_IN_PROGRESS, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Cannot enable '" + extensionId + "': MineBridge is shutting down.");
            }
            subsystem.clearRuntimeErrors(extensionId);
            boolean enabled = subsystem.enableSingleExtension(reg);
            lastOperationByExt.put(extensionId, OperationType.ENABLE);
            if (enabled) {
                return result(OperationType.ENABLE, OperationStatus.SUCCESS, extensionId,
                        List.of(extensionId), List.of(), List.of(), List.of(),
                        "Enabled extension '" + extensionId + "' v" + reg.getDescriptor().getVersion() + ".");
            }
            List<String> errors = subsystem.getRuntimeErrors(extensionId);
            String detail = errors.isEmpty() ? "onExtensionEnable threw an exception." : errors.get(errors.size() - 1);
            return result(OperationType.ENABLE, OperationStatus.CALLBACK_FAILED, extensionId,
                    List.of(), List.of(extensionId), List.of(), List.of(),
                    "Failed to enable '" + extensionId + "': " + detail);
        } finally {
            synchronized (lifecycleLock) {
                inProgressExtensions.remove(extensionId);
            }
        }
    }

    public LifecycleOperationResult reload(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (lifecycleLock) {
            if (subsystem.isShutdownStarted()) {
                return result(OperationType.RELOAD, OperationStatus.SHUTDOWN_IN_PROGRESS, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Cannot reload '" + extensionId + "': MineBridge is shutting down.");
            }
            if (subsystem.findRegistration(extensionId) == null) {
                return result(OperationType.RELOAD, OperationStatus.NOT_FOUND, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Unknown extension '" + extensionId + "'.");
            }
            if (inProgressExtensions.contains(extensionId)) {
                return result(OperationType.RELOAD, OperationStatus.CONFLICTING_OPERATION, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Another lifecycle operation is already in progress for '" + extensionId + "'.");
            }
            if (!subsystem.isExtensionEnabled(extensionId)) {
                return result(OperationType.RELOAD, OperationStatus.INVALID_STATE, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Cannot reload '" + extensionId + "': extension is not currently enabled.");
            }
            inProgressExtensions.add(extensionId);
        }

        try {
            if (subsystem.isShutdownStarted()) {
                return result(OperationType.RELOAD, OperationStatus.SHUTDOWN_IN_PROGRESS, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Cannot reload '" + extensionId + "': MineBridge is shutting down.");
            }
            boolean reloaded = subsystem.reloadSingleExtension(extensionId);
            lastOperationByExt.put(extensionId, OperationType.RELOAD);
            if (reloaded) {
                return result(OperationType.RELOAD, OperationStatus.SUCCESS, extensionId,
                        List.of(extensionId), List.of(), List.of(), List.of(),
                        "Reloaded extension '" + extensionId + "' (previous state preserved on failure: N/A).");
            }
            return result(OperationType.RELOAD, OperationStatus.CALLBACK_FAILED, extensionId,
                    List.of(), List.of(extensionId), List.of(), List.of(),
                    "Reload failed for '" + extensionId + "'; previous registrations and dispatch generation were preserved.");
        } finally {
            synchronized (lifecycleLock) {
                inProgressExtensions.remove(extensionId);
            }
        }
    }

    public LifecycleOperationResult disable(String extensionId, boolean cascade) {
        return disableAsync(extensionId, cascade, Runnable::run).join();
    }

    public CompletableFuture<LifecycleOperationResult> disableAsync(
            String extensionId,
            boolean cascade,
            Executor callbackExecutor) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        Objects.requireNonNull(callbackExecutor, "callbackExecutor must not be null");

        List<String> targets;
        List<String> activeDependents;
        synchronized (lifecycleLock) {
            if (subsystem.isShutdownStarted()) {
                return CompletableFuture.completedFuture(result(
                        OperationType.DISABLE, OperationStatus.SHUTDOWN_IN_PROGRESS, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Cannot disable '" + extensionId + "': MineBridge is shutting down."));
            }
            if (subsystem.findRegistration(extensionId) == null) {
                return CompletableFuture.completedFuture(result(
                        OperationType.DISABLE, OperationStatus.NOT_FOUND, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Unknown extension '" + extensionId + "'."));
            }
            if (!subsystem.isExtensionEnabled(extensionId)) {
                return CompletableFuture.completedFuture(result(
                        OperationType.DISABLE, OperationStatus.INVALID_STATE, extensionId,
                        List.of(), List.of(), List.of(), List.of(),
                        "Extension '" + extensionId + "' is already disabled."));
            }

            activeDependents = findActiveTransitiveDependentsReverseOrder(extensionId);
            if (!cascade && !activeDependents.isEmpty()) {
                return CompletableFuture.completedFuture(result(
                        OperationType.DISABLE, OperationStatus.DEPENDENCY_CONFLICT, extensionId,
                        List.of(), List.of(), activeDependents, activeDependents,
                        "Cannot disable '" + extensionId + "' while active dependents exist: "
                                + String.join(", ", activeDependents)
                                + ". Use --cascade to disable dependent extensions first."));
            }

            targets = new ArrayList<>(activeDependents.size() + 1);
            targets.addAll(activeDependents);
            targets.add(extensionId);

            for (String target : targets) {
                if (inProgressExtensions.contains(target)) {
                    return CompletableFuture.completedFuture(result(
                            OperationType.DISABLE, OperationStatus.CONFLICTING_OPERATION, extensionId,
                            List.of(), List.of(), List.of(), activeDependents,
                            "Another lifecycle operation is already in progress for '" + target + "'."));
                }
            }
            inProgressExtensions.addAll(targets);
        }

        return CompletableFuture.supplyAsync(
                () -> executeSequentialDisable(extensionId, targets, activeDependents, callbackExecutor),
                subsystem.getLifecycleAsyncExecutor())
                .whenComplete((ignored, error) -> {
                    synchronized (lifecycleLock) {
                        inProgressExtensions.removeAll(targets);
                    }
                });
    }

    private LifecycleOperationResult executeSequentialDisable(
            String requestedId,
            List<String> targets,
            List<String> activeDependents,
            Executor callbackExecutor) {
        List<String> disabled = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        List<String> remaining = new ArrayList<>();

        for (int i = 0; i < targets.size(); i++) {
            String target = targets.get(i);
            if (subsystem.isShutdownStarted()) {
                for (int j = i; j < targets.size(); j++) {
                    if (subsystem.isExtensionEnabled(targets.get(j))) {
                        remaining.add(targets.get(j));
                    }
                }
                return result(OperationType.DISABLE, OperationStatus.SHUTDOWN_IN_PROGRESS, requestedId,
                        disabled, failed, remaining, activeDependents,
                        "Disable aborted because MineBridge shutdown began.");
            }

            ExtensionDispatchGate gate = subsystem.getGateIfManaged(target);
            if (gate != null) {
                gate.beginDisable();
                try {
                    gate.awaitDrain(subsystem.getShutdownGracePeriodNanos());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            subsystem.getDispatcher().detachAndCancelStragglers(target);

            if (subsystem.isShutdownStarted()) {
                for (int j = i; j < targets.size(); j++) {
                    if (subsystem.isExtensionEnabled(targets.get(j))) {
                        remaining.add(targets.get(j));
                    }
                }
                return result(OperationType.DISABLE, OperationStatus.SHUTDOWN_IN_PROGRESS, requestedId,
                        disabled, failed, remaining, activeDependents,
                        "Disable aborted because MineBridge shutdown began.");
            }

            CompletableFuture<Boolean> callbackFuture = new CompletableFuture<>();
            try {
                callbackExecutor.execute(() -> {
                    try {
                        if (subsystem.isShutdownStarted()) {
                            callbackFuture.complete(null);
                            return;
                        }
                        boolean clean = subsystem.completeSingleExtensionDisable(target);
                        lastOperationByExt.put(target, OperationType.DISABLE);
                        callbackFuture.complete(clean);
                    } catch (Throwable t) {
                        callbackFuture.completeExceptionally(t);
                    }
                });
            } catch (Throwable scheduleFailure) {
                failed.add(target);
                for (int j = i + 1; j < targets.size(); j++) {
                    if (subsystem.isExtensionEnabled(targets.get(j))) {
                        remaining.add(targets.get(j));
                    }
                }
                return result(OperationType.DISABLE,
                        disabled.isEmpty() ? OperationStatus.CALLBACK_FAILED : OperationStatus.PARTIAL_FAILURE,
                        requestedId, disabled, failed, remaining, activeDependents,
                        "Failed to schedule disable callback for '" + target + "': " + scheduleFailure.getMessage());
            }

            Boolean clean = callbackFuture.join();
            if (clean == null) {
                for (int j = i; j < targets.size(); j++) {
                    if (subsystem.isExtensionEnabled(targets.get(j))) {
                        remaining.add(targets.get(j));
                    }
                }
                return result(OperationType.DISABLE, OperationStatus.SHUTDOWN_IN_PROGRESS, requestedId,
                        disabled, failed, remaining, activeDependents,
                        "Disable aborted because MineBridge shutdown began.");
            }
            if (!clean) {
                failed.add(target);
                for (int j = i + 1; j < targets.size(); j++) {
                    if (subsystem.isExtensionEnabled(targets.get(j))) {
                        remaining.add(targets.get(j));
                    }
                }
                OperationStatus status = (disabled.isEmpty() && remaining.isEmpty())
                        ? OperationStatus.CALLBACK_FAILED
                        : OperationStatus.PARTIAL_FAILURE;
                return result(OperationType.DISABLE, status, requestedId,
                        disabled, failed, remaining, activeDependents,
                        "Extension '" + target + "' threw during onExtensionDisable (resources cleaned up); "
                                + (remaining.isEmpty()
                                        ? "no remaining targets."
                                        : "stopped cascade; still enabled: " + String.join(", ", remaining) + "."));
            }
            disabled.add(target);
        }

        String msg = disabled.size() == 1
                ? "Disabled extension '" + requestedId + "'."
                : "Disabled extensions in dependency order: " + String.join(" -> ", disabled) + ".";
        return result(OperationType.DISABLE, OperationStatus.SUCCESS, requestedId,
                disabled, List.of(), List.of(), activeDependents, msg);
    }

    /**
     * Checks whether an extension currently has an active controller lifecycle operation.
     */
    boolean isOperationInProgress(String extensionId) {
        synchronized (lifecycleLock) {
            return inProgressExtensions.contains(extensionId);
        }
    }

    private List<String> findActiveTransitiveDependentsReverseOrder(String providerId) {
        Map<String, ExtensionDescriptor> descriptors = descriptorMap();
        Set<String> enabled = new LinkedHashSet<>(subsystem.getEnabledExtensionOrderSnapshot());

        // Build reverse adjacency: provider -> direct active dependents
        Map<String, List<String>> directDependents = new LinkedHashMap<>();
        for (String extId : enabled) {
            ExtensionDescriptor desc = descriptors.get(extId);
            if (desc == null) {
                continue;
            }
            for (ExtensionDependency dep : desc.getDependencies()) {
                if (dep.isRequired() && enabled.contains(dep.extensionId())) {
                    directDependents.computeIfAbsent(dep.extensionId(), ignored -> new ArrayList<>()).add(extId);
                }
            }
        }

        Set<String> transitive = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(providerId);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (String dep : directDependents.getOrDefault(current, List.of())) {
                if (!dep.equals(providerId) && transitive.add(dep)) {
                    queue.add(dep);
                }
            }
        }

        // Order transitive dependents in reverse enable order (dependents before their providers).
        List<String> ordered = new ArrayList<>();
        List<String> enableOrder = subsystem.getEnabledExtensionOrderSnapshot();
        for (int i = enableOrder.size() - 1; i >= 0; i--) {
            String id = enableOrder.get(i);
            if (transitive.contains(id)) {
                ordered.add(id);
            }
        }
        return List.copyOf(ordered);
    }

    private Map<String, ExtensionDescriptor> descriptorMap() {
        Map<String, ExtensionDescriptor> map = new LinkedHashMap<>();
        for (MineBridgeBootstrap.Registration reg : subsystem.getBootstrapRegistrations()) {
            map.put(reg.getDescriptor().getId(), reg.getDescriptor());
        }
        return map;
    }

    private static LifecycleOperationResult result(
            OperationType op,
            OperationStatus status,
            String target,
            List<String> affected,
            List<String> failed,
            List<String> remaining,
            List<String> activeDependents,
            String message) {
        return new LifecycleOperationResult(op, status, target, affected, failed, remaining, activeDependents, message);
    }
}
