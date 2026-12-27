package com.minebridge.core.command.resilience;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.extension.ExtensionDependency;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.ExtensionVersion;
import com.minebridge.api.extension.MineBridgeBootstrap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Deterministic extension dependency and compatibility resolver.
 *
 * <p>Validates extension semantic versions, MineBridge API compatibility bounds,
 * required/optional dependency version ranges, and circular dependencies, producing a
 * deterministic topological enable order (breaking ties by registration order) and
 * reverse shutdown order.
 */
public final class ExtensionDependencyResolver {

    public ResolutionResult resolve(
            List<MineBridgeBootstrap.Registration> registrations,
            ApiVersion coreApiVersion) {
        Objects.requireNonNull(registrations, "registrations must not be null");
        Objects.requireNonNull(coreApiVersion, "coreApiVersion must not be null");

        Map<String, MineBridgeBootstrap.Registration> byId = new LinkedHashMap<>();
        Map<String, Integer> regIndex = new LinkedHashMap<>();
        Map<String, ExtensionVersion> parsedVersions = new LinkedHashMap<>();
        Map<String, Boolean> apiCompatibleMap = new LinkedHashMap<>();
        Map<String, Set<String>> warningsByExt = new LinkedHashMap<>();
        Map<String, Set<String>> errorsByExt = new LinkedHashMap<>();
        Set<String> rejected = new LinkedHashSet<>();

        int index = 0;
        for (MineBridgeBootstrap.Registration reg : registrations) {
            ExtensionDescriptor descriptor = reg.getDescriptor();
            String id = descriptor.getId();
            byId.put(id, reg);
            regIndex.put(id, index++);
            warningsByExt.put(id, new LinkedHashSet<>());
            errorsByExt.put(id, new LinkedHashSet<>());

            boolean versionValid = true;
            try {
                parsedVersions.put(id, ExtensionVersion.parse(descriptor.getVersion()));
            } catch (IllegalArgumentException ex) {
                versionValid = false;
                errorsByExt.get(id).add(
                        "Invalid extension version '" + descriptor.getVersion() + "': " + ex.getMessage());
            }

            boolean apiOk = checkApiCompatibility(descriptor, coreApiVersion, errorsByExt.get(id));
            apiCompatibleMap.put(id, apiOk);

            if (!versionValid || !apiOk) {
                rejected.add(id);
            }
        }

        // Iteratively validate required dependencies and propagate failures transitively.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String id : byId.keySet()) {
                if (rejected.contains(id)) {
                    continue;
                }
                ExtensionDescriptor descriptor = byId.get(id).getDescriptor();
                for (ExtensionDependency dep : descriptor.getDependencies()) {
                    if (!dep.isRequired()) {
                        continue;
                    }
                    String targetId = dep.extensionId();
                    if (!byId.containsKey(targetId)) {
                        errorsByExt.get(id).add(
                                "Missing required dependency '" + targetId + "' (" + dep.versionRange() + ")");
                        rejected.add(id);
                        changed = true;
                        break;
                    }
                    if (rejected.contains(targetId)) {
                        errorsByExt.get(id).add(
                                "Required dependency '" + targetId + "' is unavailable due to earlier errors");
                        rejected.add(id);
                        changed = true;
                        break;
                    }
                    ExtensionVersion targetVersion = parsedVersions.get(targetId);
                    if (targetVersion == null || !dep.versionRange().contains(targetVersion)) {
                        errorsByExt.get(id).add(
                                "Incompatible required dependency '" + targetId + "' version "
                                        + (targetVersion != null ? targetVersion : byId.get(targetId).getDescriptor().getVersion())
                                        + " (expected " + dep.versionRange() + ")");
                        rejected.add(id);
                        changed = true;
                        break;
                    }
                }
            }
        }

        // Detect cycles among remaining extensions' required dependencies.
        detectAndRejectRequiredCycles(byId, rejected, errorsByExt);

        // Propagate any cycle rejections to transitive required dependents.
        boolean cyclePropagated = true;
        while (cyclePropagated) {
            cyclePropagated = false;
            for (String id : byId.keySet()) {
                if (rejected.contains(id)) {
                    continue;
                }
                for (ExtensionDependency dep : byId.get(id).getDescriptor().getDependencies()) {
                    if (dep.isRequired() && rejected.contains(dep.extensionId())) {
                        errorsByExt.get(id).add(
                                "Required dependency '" + dep.extensionId() + "' is unavailable due to a dependency cycle");
                        rejected.add(id);
                        cyclePropagated = true;
                        break;
                    }
                }
            }
        }

        // Evaluate optional dependencies for surviving extensions and collect active ordering edges.
        List<String> eligibleIds = new ArrayList<>();
        for (String id : byId.keySet()) {
            if (!rejected.contains(id)) {
                eligibleIds.add(id);
            }
        }

        Map<String, Set<String>> activeOptionalEdges = new LinkedHashMap<>();
        for (String id : eligibleIds) {
            activeOptionalEdges.put(id, new LinkedHashSet<>());
            for (ExtensionDependency dep : byId.get(id).getDescriptor().getDependencies()) {
                if (dep.isRequired()) {
                    continue;
                }
                String targetId = dep.extensionId();
                if (!byId.containsKey(targetId)) {
                    warningsByExt.get(id).add(
                            "Missing optional dependency '" + targetId + "' (" + dep.versionRange() + ")");
                } else if (rejected.contains(targetId)) {
                    warningsByExt.get(id).add(
                            "Optional dependency '" + targetId + "' is unavailable due to validation/dependency errors");
                } else {
                    ExtensionVersion targetVersion = parsedVersions.get(targetId);
                    if (targetVersion == null || !dep.versionRange().contains(targetVersion)) {
                        warningsByExt.get(id).add(
                                "Incompatible optional dependency '" + targetId + "' version "
                                        + (targetVersion != null ? targetVersion : byId.get(targetId).getDescriptor().getVersion())
                                        + " (expected " + dep.versionRange() + ")");
                    } else {
                        activeOptionalEdges.get(id).add(targetId);
                    }
                }
            }
        }

        // Topological sort with required edges + compatible optional edges.
        // If an optional edge introduces an ordering cycle, drop conflicting optional edges deterministically.
        List<String> orderedIds = topologicalSort(eligibleIds, byId, activeOptionalEdges, regIndex, warningsByExt);

        List<MineBridgeBootstrap.Registration> enableOrder = new ArrayList<>(orderedIds.size());
        for (String id : orderedIds) {
            enableOrder.add(byId.get(id));
        }
        List<MineBridgeBootstrap.Registration> shutdownOrder = new ArrayList<>(enableOrder);
        Collections.reverse(shutdownOrder);

        Map<String, ExtensionResolutionStatus> statuses = new LinkedHashMap<>();
        for (String id : byId.keySet()) {
            ExtensionDescriptor descriptor = byId.get(id).getDescriptor();
            List<String> requiredDeps = new ArrayList<>();
            List<String> optionalDeps = new ArrayList<>();
            for (ExtensionDependency dep : descriptor.getDependencies()) {
                if (dep.isRequired()) {
                    requiredDeps.add(dep.extensionId());
                } else {
                    optionalDeps.add(dep.extensionId());
                }
            }
            boolean eligible = !rejected.contains(id);
            statuses.put(id, new ExtensionResolutionStatus(
                    id,
                    descriptor.getVersion(),
                    Optional.ofNullable(parsedVersions.get(id)),
                    Boolean.TRUE.equals(apiCompatibleMap.get(id)),
                    eligible,
                    eligible,
                    List.copyOf(requiredDeps),
                    List.copyOf(optionalDeps),
                    List.copyOf(warningsByExt.get(id)),
                    List.copyOf(errorsByExt.get(id))
            ));
        }

        return new ResolutionResult(
                List.copyOf(enableOrder),
                List.copyOf(shutdownOrder),
                Collections.unmodifiableMap(statuses)
        );
    }

    private static boolean checkApiCompatibility(
            ExtensionDescriptor descriptor,
            ApiVersion coreApiVersion,
            Set<String> errors) {
        boolean ok = true;
        if (!coreApiVersion.isCompatibleWith(descriptor.getMinimumApiVersion())) {
            errors.add("Incompatible minimum API version " + descriptor.getMinimumApiVersion()
                    + " (core supports " + coreApiVersion + ")");
            ok = false;
        }
        Optional<ApiVersion> maxApi = descriptor.getMaximumApiVersion();
        if (maxApi.isPresent() && coreApiVersion.compareTo(maxApi.get()) > 0) {
            errors.add("Incompatible maximum API version " + maxApi.get()
                    + " (core is " + coreApiVersion + ")");
            ok = false;
        }
        return ok;
    }

    private static void detectAndRejectRequiredCycles(
            Map<String, MineBridgeBootstrap.Registration> byId,
            Set<String> rejected,
            Map<String, Set<String>> errorsByExt) {
        // 0 = unvisited, 1 = visiting, 2 = visited
        Map<String, Integer> state = new LinkedHashMap<>();
        Deque<String> stack = new ArrayDeque<>();

        for (String id : byId.keySet()) {
            if (rejected.contains(id)) {
                continue;
            }
            if (state.getOrDefault(id, 0) == 0) {
                dfsRequired(id, byId, rejected, state, stack, errorsByExt);
            }
        }
    }

    private static void dfsRequired(
            String current,
            Map<String, MineBridgeBootstrap.Registration> byId,
            Set<String> rejected,
            Map<String, Integer> state,
            Deque<String> stack,
            Map<String, Set<String>> errorsByExt) {
        state.put(current, 1);
        stack.addLast(current);

        for (ExtensionDependency dep : byId.get(current).getDescriptor().getDependencies()) {
            if (!dep.isRequired()) {
                continue;
            }
            String next = dep.extensionId();
            if (rejected.contains(next)) {
                continue;
            }
            int nextState = state.getOrDefault(next, 0);
            if (nextState == 0) {
                dfsRequired(next, byId, rejected, state, stack, errorsByExt);
            } else if (nextState == 1) {
                // Reconstruct exact cycle path: next -> ... -> current -> next
                List<String> cycle = new ArrayList<>();
                boolean inCycle = false;
                for (String node : stack) {
                    if (node.equals(next)) {
                        inCycle = true;
                    }
                    if (inCycle) {
                        cycle.add(node);
                    }
                }
                cycle.add(next);
                String cyclePath = String.join(" -> ", cycle);
                for (int i = 0; i < cycle.size() - 1; i++) {
                    String participant = cycle.get(i);
                    errorsByExt.get(participant).add("Circular dependency detected: " + cyclePath);
                    rejected.add(participant);
                }
            }
        }

        stack.removeLast();
        state.put(current, 2);
    }

    private static List<String> topologicalSort(
            List<String> eligibleIds,
            Map<String, MineBridgeBootstrap.Registration> byId,
            Map<String, Set<String>> activeOptionalEdges,
            Map<String, Integer> regIndex,
            Map<String, Set<String>> warningsByExt) {
        List<String> result = runKahn(eligibleIds, byId, activeOptionalEdges, regIndex);
        if (result.size() == eligibleIds.size()) {
            return result;
        }
        // Only an optional dependency edge could cause a cycle here because required cycles were already rejected.
        // Drop optional edges on nodes not yet ordered and re-run deterministically.
        Set<String> orderedSet = new LinkedHashSet<>(result);
        for (String id : eligibleIds) {
            if (!orderedSet.contains(id) && !activeOptionalEdges.get(id).isEmpty()) {
                for (String optTarget : activeOptionalEdges.get(id)) {
                    warningsByExt.get(id).add(
                            "Ignoring optional dependency ordering on '" + optTarget + "' due to circular ordering");
                }
                activeOptionalEdges.get(id).clear();
            }
        }
        return runKahn(eligibleIds, byId, activeOptionalEdges, regIndex);
    }

    private static List<String> runKahn(
            List<String> eligibleIds,
            Map<String, MineBridgeBootstrap.Registration> byId,
            Map<String, Set<String>> activeOptionalEdges,
            Map<String, Integer> regIndex) {
        Map<String, Set<String>> dependents = new LinkedHashMap<>();
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        for (String id : eligibleIds) {
            dependents.put(id, new LinkedHashSet<>());
            inDegree.put(id, 0);
        }

        for (String id : eligibleIds) {
            for (ExtensionDependency dep : byId.get(id).getDescriptor().getDependencies()) {
                if (dep.isRequired()) {
                    String target = dep.extensionId();
                    if (dependents.containsKey(target) && dependents.get(target).add(id)) {
                        inDegree.put(id, inDegree.get(id) + 1);
                    }
                }
            }
            for (String optTarget : activeOptionalEdges.getOrDefault(id, Set.of())) {
                if (dependents.containsKey(optTarget) && dependents.get(optTarget).add(id)) {
                    inDegree.put(id, inDegree.get(id) + 1);
                }
            }
        }

        PriorityQueue<String> ready = new PriorityQueue<>(Comparator.comparingInt(regIndex::get));
        for (String id : eligibleIds) {
            if (inDegree.get(id) == 0) {
                ready.add(id);
            }
        }

        List<String> ordered = new ArrayList<>(eligibleIds.size());
        while (!ready.isEmpty()) {
            String current = ready.poll();
            ordered.add(current);
            for (String dependent : dependents.get(current)) {
                int updated = inDegree.get(dependent) - 1;
                inDegree.put(dependent, updated);
                if (updated == 0) {
                    ready.add(dependent);
                }
            }
        }
        return ordered;
    }

    public record ExtensionResolutionStatus(
            String extensionId,
            String rawVersion,
            Optional<ExtensionVersion> parsedVersion,
            boolean apiCompatible,
            boolean dependencyResolved,
            boolean eligibleForEnable,
            List<String> requiredDependencies,
            List<String> optionalDependencies,
            List<String> warnings,
            List<String> errors) {
        public ExtensionResolutionStatus {
            Objects.requireNonNull(extensionId, "extensionId must not be null");
            Objects.requireNonNull(rawVersion, "rawVersion must not be null");
            Objects.requireNonNull(parsedVersion, "parsedVersion must not be null");
            requiredDependencies = List.copyOf(requiredDependencies);
            optionalDependencies = List.copyOf(optionalDependencies);
            warnings = List.copyOf(warnings);
            errors = List.copyOf(errors);
        }
    }

    public record ResolutionResult(
            List<MineBridgeBootstrap.Registration> enableOrder,
            List<MineBridgeBootstrap.Registration> shutdownOrder,
            Map<String, ExtensionResolutionStatus> statuses) {
        public ResolutionResult {
            enableOrder = List.copyOf(enableOrder);
            shutdownOrder = List.copyOf(shutdownOrder);
            statuses = Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
        }

        public static ResolutionResult empty() {
            return new ResolutionResult(List.of(), List.of(), Map.of());
        }
    }
}
