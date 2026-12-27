package com.minebridge.core.command.component;

import com.minebridge.api.component.ButtonInteractionHandler;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.component.ComponentRouteMatch;
import com.minebridge.api.component.ModalSubmitHandler;
import com.minebridge.api.component.SelectMenuInteractionHandler;
import com.minebridge.core.command.sync.CoreCommandRegistry.ExtensionRegistrationState;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Authoritative Core component route registry enforcing per-extension ownership,
 * {@code mb:<extensionId>:<localId>} length limits, per-extension route caps,
 * transactional enable/reload staging, and lock-free {@link ComponentRouter} snapshots.
 */
public final class CoreComponentRegistry {

    public static final int DEFAULT_MAX_ROUTES_PER_EXTENSION = 256;

    private record RouteKey(ComponentRouter.ComponentKind kind, ComponentRouteMatch match, String pattern) {
    }

    private static final class ExtensionRecord {
        private ExtensionRegistrationState state = ExtensionRegistrationState.NOT_ENABLED;
        private long generation = 1L;
        private long previousGeneration = 1L;
        private boolean transactionActive;
        private Map<RouteKey, Object> committed = new LinkedHashMap<>();
        private Map<RouteKey, Object> staged;
    }

    private final Object registryLock = new Object();
    private final Map<String, ExtensionRecord> extensions = new HashMap<>();
    private final ComponentRouter router;
    private final int maxRoutesPerExtension;
    private boolean shuttingDown;

    public CoreComponentRegistry(ComponentRouter router) {
        this(router, DEFAULT_MAX_ROUTES_PER_EXTENSION);
    }

    public CoreComponentRegistry(ComponentRouter router, int maxRoutesPerExtension) {
        this.router = Objects.requireNonNull(router, "router must not be null");
        if (maxRoutesPerExtension <= 0) {
            throw new IllegalArgumentException("maxRoutesPerExtension must be positive");
        }
        this.maxRoutesPerExtension = maxRoutesPerExtension;
    }

    public ComponentRegistrar createRegistrar(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
        }
        return new ExtensionRegistrar(extensionId);
    }

    public long beginEnable(String extensionId, long generation) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            if (shuttingDown) {
                throw new IllegalStateException("Component registry is shutting down");
            }
            ExtensionRecord record = extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
            record.state = ExtensionRegistrationState.ENABLING;
            record.generation = generation;
            record.transactionActive = true;
            record.staged = new LinkedHashMap<>();
            return record.generation;
        }
    }

    public void commitEnable(String extensionId) {
        commitTransaction(extensionId);
    }

    public void rollbackEnable(String extensionId) {
        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            if (record != null) {
                record.generation = record.previousGeneration;
                record.transactionActive = false;
                record.staged = null;
                record.committed.clear();
                record.state = ExtensionRegistrationState.DISABLED;
                publishRouterSnapshotLocked();
            }
        }
    }

    public long beginReload(String extensionId, long nextGeneration) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            if (shuttingDown) {
                throw new IllegalStateException("Component registry is shutting down");
            }
            ExtensionRecord record = extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
            record.state = ExtensionRegistrationState.RELOADING;
            record.previousGeneration = record.generation;
            record.generation = nextGeneration;
            record.transactionActive = true;
            record.staged = new LinkedHashMap<>();
            return record.generation;
        }
    }

    public void commitReload(String extensionId) {
        commitTransaction(extensionId);
    }

    public void rollbackReload(String extensionId) {
        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            if (record != null) {
                record.generation = record.previousGeneration;
                record.transactionActive = false;
                record.staged = null;
                record.state = shuttingDown
                        ? ExtensionRegistrationState.DISABLING
                        : ExtensionRegistrationState.ENABLED;
                publishRouterSnapshotLocked();
            }
        }
    }

    public void disableExtension(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            ExtensionRecord record = extensions.computeIfAbsent(extensionId, ignored -> new ExtensionRecord());
            record.state = ExtensionRegistrationState.DISABLED;
            record.generation++;
            record.transactionActive = false;
            record.staged = null;
            record.committed.clear();
            publishRouterSnapshotLocked();
        }
    }

    public int getCommittedRouteCount(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            return record != null ? record.committed.size() : 0;
        }
    }

    public void beginShutdown() {
        synchronized (registryLock) {
            shuttingDown = true;
            for (ExtensionRecord record : extensions.values()) {
                if (record.state != ExtensionRegistrationState.DISABLED) {
                    record.state = ExtensionRegistrationState.DISABLING;
                }
            }
        }
    }

    public void clearAllOnShutdown() {
        synchronized (registryLock) {
            shuttingDown = true;
            for (ExtensionRecord record : extensions.values()) {
                record.state = ExtensionRegistrationState.DISABLED;
                record.transactionActive = false;
                record.staged = null;
                record.committed.clear();
            }
            router.clear();
        }
    }

    private void commitTransaction(String extensionId) {
        synchronized (registryLock) {
            ExtensionRecord record = extensions.get(extensionId);
            if (shuttingDown
                    || record == null
                    || !record.transactionActive
                    || record.state == ExtensionRegistrationState.DISABLING
                    || record.state == ExtensionRegistrationState.DISABLED) {
                throw new IllegalStateException("No active component transaction for extension '" + extensionId + "'");
            }
            record.committed = new LinkedHashMap<>(record.staged);
            record.staged = null;
            record.transactionActive = false;
            record.state = ExtensionRegistrationState.ENABLED;
            publishRouterSnapshotLocked();
        }
    }

    private void publishRouterSnapshotLocked() {
        Map<String, ComponentRouter.ExtensionRoutes> snapshot = new HashMap<>();
        for (Map.Entry<String, ExtensionRecord> entry : extensions.entrySet()) {
            ExtensionRecord record = entry.getValue();
            if (record.committed.isEmpty()) {
                continue;
            }
            Map<String, ButtonInteractionHandler> exactButtons = new HashMap<>();
            Map<String, ButtonInteractionHandler> prefixButtons = new HashMap<>();
            Map<String, SelectMenuInteractionHandler> exactSelects = new HashMap<>();
            Map<String, SelectMenuInteractionHandler> prefixSelects = new HashMap<>();
            Map<String, ModalSubmitHandler> exactModals = new HashMap<>();
            Map<String, ModalSubmitHandler> prefixModals = new HashMap<>();

            for (Map.Entry<RouteKey, Object> route : record.committed.entrySet()) {
                RouteKey key = route.getKey();
                Object handler = route.getValue();
                switch (key.kind()) {
                    case BUTTON -> {
                        ButtonInteractionHandler bh = (ButtonInteractionHandler) handler;
                        if (key.match() == ComponentRouteMatch.EXACT) {
                            exactButtons.put(key.pattern(), bh);
                        } else {
                            prefixButtons.put(key.pattern(), bh);
                        }
                    }
                    case SELECT_MENU -> {
                        SelectMenuInteractionHandler sh = (SelectMenuInteractionHandler) handler;
                        if (key.match() == ComponentRouteMatch.EXACT) {
                            exactSelects.put(key.pattern(), sh);
                        } else {
                            prefixSelects.put(key.pattern(), sh);
                        }
                    }
                    case MODAL -> {
                        ModalSubmitHandler mh = (ModalSubmitHandler) handler;
                        if (key.match() == ComponentRouteMatch.EXACT) {
                            exactModals.put(key.pattern(), mh);
                        } else {
                            prefixModals.put(key.pattern(), mh);
                        }
                    }
                }
            }

            snapshot.put(entry.getKey(), new ComponentRouter.ExtensionRoutes(
                    record.generation,
                    Map.copyOf(exactButtons),
                    ComponentRouter.sortPrefixesDescending(prefixButtons),
                    Map.copyOf(exactSelects),
                    ComponentRouter.sortPrefixesDescending(prefixSelects),
                    Map.copyOf(exactModals),
                    ComponentRouter.sortPrefixesDescending(prefixModals)));
        }
        router.publishSnapshot(snapshot);
    }

    private final class ExtensionRegistrar implements ComponentRegistrar {
        private final String extensionId;

        private ExtensionRegistrar(String extensionId) {
            this.extensionId = extensionId;
        }

        @Override
        public void registerButton(String routePattern, ComponentRouteMatch match, ButtonInteractionHandler handler) {
            registerRoute(ComponentRouter.ComponentKind.BUTTON, routePattern, match, handler);
        }

        @Override
        public void registerSelectMenu(String routePattern, ComponentRouteMatch match, SelectMenuInteractionHandler handler) {
            registerRoute(ComponentRouter.ComponentKind.SELECT_MENU, routePattern, match, handler);
        }

        @Override
        public void registerModal(String routePattern, ComponentRouteMatch match, ModalSubmitHandler handler) {
            registerRoute(ComponentRouter.ComponentKind.MODAL, routePattern, match, handler);
        }

        @Override
        public boolean unregisterButton(String routePattern, ComponentRouteMatch match) {
            return unregisterRoute(ComponentRouter.ComponentKind.BUTTON, routePattern, match);
        }

        @Override
        public boolean unregisterSelectMenu(String routePattern, ComponentRouteMatch match) {
            return unregisterRoute(ComponentRouter.ComponentKind.SELECT_MENU, routePattern, match);
        }

        @Override
        public boolean unregisterModal(String routePattern, ComponentRouteMatch match) {
            return unregisterRoute(ComponentRouter.ComponentKind.MODAL, routePattern, match);
        }

        @Override
        public void unregisterAll() {
            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                if (record.transactionActive) {
                    record.staged.clear();
                    return;
                }
                if (!record.committed.isEmpty()) {
                    record.committed.clear();
                    publishRouterSnapshotLocked();
                }
            }
        }

        private void registerRoute(
                ComponentRouter.ComponentKind kind,
                String routePattern,
                ComponentRouteMatch match,
                Object handler) {
            Objects.requireNonNull(routePattern, "routePattern must not be null");
            Objects.requireNonNull(match, "match must not be null");
            Objects.requireNonNull(handler, "handler must not be null");
            ComponentWireIdCodec.validateRoutePatternForExtension(extensionId, routePattern);

            RouteKey key = new RouteKey(kind, match, routePattern);
            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                Map<RouteKey, Object> target = record.transactionActive ? record.staged : record.committed;
                if (target.containsKey(key)) {
                    throw new IllegalArgumentException(
                            "Duplicate " + kind + " " + match + " route '" + routePattern
                                    + "' for extension '" + extensionId + "'");
                }
                if (target.size() >= maxRoutesPerExtension) {
                    throw new IllegalStateException(
                            "Component route limit (" + maxRoutesPerExtension
                                    + ") exceeded for extension '" + extensionId + "'");
                }
                target.put(key, handler);
                if (!record.transactionActive) {
                    publishRouterSnapshotLocked();
                }
            }
        }

        private boolean unregisterRoute(
                ComponentRouter.ComponentKind kind,
                String routePattern,
                ComponentRouteMatch match) {
            Objects.requireNonNull(routePattern, "routePattern must not be null");
            Objects.requireNonNull(match, "match must not be null");
            RouteKey key = new RouteKey(kind, match, routePattern);
            synchronized (registryLock) {
                ExtensionRecord record = requireMutableRecordLocked();
                Map<RouteKey, Object> target = record.transactionActive ? record.staged : record.committed;
                boolean removed = target.remove(key) != null;
                if (removed && !record.transactionActive) {
                    publishRouterSnapshotLocked();
                }
                return removed;
            }
        }

        private ExtensionRecord requireMutableRecordLocked() {
            ExtensionRecord record = extensions.get(extensionId);
            if (shuttingDown
                    || record == null
                    || record.state == ExtensionRegistrationState.NOT_ENABLED
                    || record.state == ExtensionRegistrationState.DISABLING
                    || record.state == ExtensionRegistrationState.DISABLED) {
                throw new IllegalStateException(
                        "Extension '" + extensionId + "' is not in an enabled or reloading state");
            }
            return record;
        }
    }
}
