package com.minebridge.core.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.discord.DiscordDirectMessageService;
import com.minebridge.api.discord.DiscordGuildEventRegistrar;
import com.minebridge.api.discord.DiscordRoleService;
import com.minebridge.api.extension.ExtensionDependency;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.ExtensionLifecycleService;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.component.ComponentRouter;
import com.minebridge.core.command.component.CoreComponentRegistry;
import com.minebridge.core.discord.CoreDiscordDirectMessageService;
import com.minebridge.core.discord.CoreDiscordRoleService;
import com.minebridge.core.discord.CoreGuildEventHub;
import com.minebridge.core.command.dispatch.CommandRouter;
import com.minebridge.core.command.dispatch.DiscordInteractionListener;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.dispatch.InteractionDeduplicator;
import com.minebridge.core.command.dispatch.InteractionDispatcher;
import com.minebridge.core.command.resilience.CoreMetricsRecorder;
import com.minebridge.core.command.resilience.InteractionFailureClassifier;
import com.minebridge.core.command.resilience.CoreShutdownCoordinator;
import com.minebridge.core.command.resilience.DiagnosticContext;
import com.minebridge.core.command.resilience.DiscordRecoveryListener;
import com.minebridge.core.command.resilience.ExtensionDependencyResolver;
import com.minebridge.core.command.resilience.ExtensionDiagnosticsService;
import com.minebridge.core.command.resilience.ExtensionHealthMonitor;
import com.minebridge.core.command.sync.CoreCommandRegistry;
import com.minebridge.core.command.sync.DiscordCommandSyncAdapter;
import com.minebridge.core.command.sync.JdaCommandSyncAdapter;
import com.minebridge.core.command.sync.ScopeKey;
import com.minebridge.core.command.sync.ScopeSyncCoordinator;
import com.minebridge.core.command.sync.SyncOutcome;
import com.minebridge.core.command.sync.SyncRetryScheduler;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Production runtime integration facade wiring Phases 3C.2 (command synchronization),
 * 3C.3 (routing and interaction dispatch), and 3C.4 (fault isolation, observability,
 * and 8-step shutdown) into {@code MineBridge-Core}.
 */
public final class CommandSubsystem {

    public static final ApiVersion SUPPORTED_API_VERSION = new ApiVersion(1, 3, 0);

    private final Path extensionsRootDir;
    private final Logger parentLogger;
    private final Consumer<String> infoLogger;
    private final Consumer<String> warnLogger;
    private final Consumer<String> errorLogger;
    private final CoreMineBridgeAPI api;
    private final CoreMineBridgeBootstrap bootstrap;

    private final CommandRouter router;
    private final ComponentRouter componentRouter;
    private final CoreMetricsRecorder metrics;
    private final ExtensionHealthMonitor healthMonitor;
    private final ScheduledExecutorService syncRetryExecutor;
    private final ExecutorService syncDispatchExecutor;
    private final ExecutorService slashExecutor;
    private final ExecutorService autocompleteExecutor;
    private final ScheduledExecutorService timeoutScheduler;
    private final SyncRetryScheduler retryScheduler;
    private final ScopeSyncCoordinator syncCoordinator;
    private final CoreCommandRegistry registry;
    private final CoreComponentRegistry componentRegistry;
    private final InteractionDeduplicator deduplicator;
    private final InteractionDispatcher dispatcher;
    private final DiscordInteractionListener interactionListener;
    private final DiscordRecoveryListener recoveryListener;
    private final CoreDiscordRoleService roleService;
    private final CoreDiscordDirectMessageService directMessageService;
    private final CoreGuildEventHub guildEventHub;
    private final long shutdownGracePeriodNanos;
    private final LongSupplier nanoTimeSource;

    private final AtomicReference<JDA> activeJda = new AtomicReference<>();
    private final AtomicReference<Set<Long>> pendingGuildIds = new AtomicReference<>();
    private final AtomicBoolean initialExtensionsEnabled = new AtomicBoolean(false);
    private final AtomicBoolean syncInitialized = new AtomicBoolean(false);
    private final AtomicBoolean shutdownExecuted = new AtomicBoolean(false);
    private final Object initLock = new Object();

    private final Map<String, ManagedExtension> managedExtensions = new ConcurrentHashMap<>();
    private final List<String> extensionOrder = Collections.synchronizedList(new ArrayList<>());
    private final ExtensionDependencyResolver dependencyResolver = new ExtensionDependencyResolver();
    private final AtomicReference<ExtensionDependencyResolver.ResolutionResult> lastResolutionResult =
            new AtomicReference<>(ExtensionDependencyResolver.ResolutionResult.empty());
    private final Map<String, List<String>> runtimeErrorsByExt = new ConcurrentHashMap<>();
    private final ExtensionDiagnosticsService diagnosticsService;
    private final ExtensionLifecycleController lifecycleController;

    public CommandSubsystem(
            String coreVersion,
            Supplier<IntegrationMode> modeSupplier,
            Path extensionsRootDir,
            Logger parentLogger,
            Consumer<String> infoLogger,
            Consumer<String> warnLogger,
            Consumer<String> errorLogger) {
        this(
                coreVersion,
                modeSupplier,
                extensionsRootDir,
                parentLogger,
                infoLogger,
                warnLogger,
                errorLogger,
                null,
                CoreShutdownCoordinator.DEFAULT_GRACE_PERIOD_NANOS,
                System::nanoTime);
    }

    public CommandSubsystem(
            String coreVersion,
            Supplier<IntegrationMode> modeSupplier,
            Path extensionsRootDir,
            Logger parentLogger,
            Consumer<String> infoLogger,
            Consumer<String> warnLogger,
            Consumer<String> errorLogger,
            DiscordCommandSyncAdapter customSyncAdapter,
            long shutdownGracePeriodNanos,
            LongSupplier nanoTimeSource) {
        this.extensionsRootDir = Objects.requireNonNull(extensionsRootDir, "extensionsRootDir must not be null");
        this.parentLogger = Objects.requireNonNull(parentLogger, "parentLogger must not be null");
        this.infoLogger = infoLogger != null ? infoLogger : msg -> {};
        this.warnLogger = warnLogger != null ? warnLogger : msg -> {};
        this.errorLogger = errorLogger != null ? errorLogger : msg -> {};
        this.shutdownGracePeriodNanos = shutdownGracePeriodNanos;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");

        this.api = new CoreMineBridgeAPI(coreVersion, modeSupplier, new CoreExtensionLifecycleService());
        this.bootstrap = new CoreMineBridgeBootstrap();

        this.router = new CommandRouter();
        this.metrics = new CoreMetricsRecorder();
        this.healthMonitor = new ExtensionHealthMonitor(this.warnLogger);

        AtomicInteger threadCounter = new AtomicInteger(1);
        this.syncRetryExecutor = Executors.newSingleThreadScheduledExecutor(
                daemonFactory("MineBridge-SyncRetry", threadCounter, this::reportUncaughtThreadFailure));
        this.syncDispatchExecutor = Executors.newSingleThreadExecutor(
                daemonFactory("MineBridge-SyncDispatch", threadCounter, this::reportUncaughtThreadFailure));
        this.slashExecutor = Executors.newCachedThreadPool(
                daemonFactory("MineBridge-Slash", threadCounter, this::reportUncaughtThreadFailure));
        this.autocompleteExecutor = Executors.newCachedThreadPool(
                daemonFactory("MineBridge-Autocomplete", threadCounter, this::reportUncaughtThreadFailure));
        this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(
                daemonFactory("MineBridge-Timeout", threadCounter, this::reportUncaughtThreadFailure));

        this.retryScheduler = new SyncRetryScheduler(syncRetryExecutor);
        DiscordCommandSyncAdapter syncAdapter = customSyncAdapter != null
                ? customSyncAdapter
                : new JdaCommandSyncAdapter(activeJda::get);

        this.syncCoordinator = new ScopeSyncCoordinator(
                syncAdapter,
                retryScheduler,
                syncDispatchExecutor,
                this.infoLogger,
                this.warnLogger,
                this.errorLogger);

        this.registry = new CoreCommandRegistry(router, syncCoordinator);
        this.componentRouter = new ComponentRouter();
        this.componentRegistry = new CoreComponentRegistry(componentRouter);
        this.deduplicator = new InteractionDeduplicator();
        this.dispatcher = new InteractionDispatcher(
                router,
                deduplicator,
                slashExecutor,
                autocompleteExecutor,
                timeoutScheduler,
                InteractionDispatcher.DEFAULT_SLASH_TIMEOUT_NANOS,
                this.nanoTimeSource);
        this.dispatcher.setComponentRouter(componentRouter);
        this.dispatcher.setObserver(new ObservabilityDispatchObserver());

        this.interactionListener = new DiscordInteractionListener(dispatcher, this.nanoTimeSource);
        this.recoveryListener = new DiscordRecoveryListener(syncCoordinator);
        this.roleService = new CoreDiscordRoleService(activeJda::get, api::getIntegrationMode);
        this.directMessageService = new CoreDiscordDirectMessageService(activeJda::get, api::getIntegrationMode);
        this.guildEventHub = new CoreGuildEventHub(slashExecutor, dispatcher::getOrCreateGate, this.parentLogger);
        this.diagnosticsService = new ExtensionDiagnosticsService(
                this.healthMonitor,
                this.metrics,
                this.registry,
                this.componentRegistry,
                this.lastResolutionResult::get,
                extId -> {
                    ManagedExtension managed = managedExtensions.get(extId);
                    return managed != null ? managed.gate : null;
                },
                extId -> runtimeErrorsByExt.getOrDefault(extId, List.of()));
        this.lifecycleController = new ExtensionLifecycleController(this);
    }

    public MineBridgeAPI getApi() {
        return api;
    }

    public MineBridgeBootstrap getBootstrap() {
        return bootstrap;
    }

    public DiscordInteractionListener getInteractionListener() {
        return interactionListener;
    }

    public DiscordRecoveryListener getRecoveryListener() {
        return recoveryListener;
    }

    public CoreGuildEventHub getGuildEventHub() {
        return guildEventHub;
    }

    public CoreDiscordRoleService getRoleService() {
        return roleService;
    }

    public CoreDiscordDirectMessageService getDirectMessageService() {
        return directMessageService;
    }

    public CoreCommandRegistry getRegistry() {
        return registry;
    }

    public CoreComponentRegistry getComponentRegistry() {
        return componentRegistry;
    }

    public ComponentRouter getComponentRouter() {
        return componentRouter;
    }

    public ScopeSyncCoordinator getSyncCoordinator() {
        return syncCoordinator;
    }

    public CommandRouter getRouter() {
        return router;
    }

    public InteractionDispatcher getDispatcher() {
        return dispatcher;
    }

    public ExtensionHealthMonitor getHealthMonitor() {
        return healthMonitor;
    }

    public CoreMetricsRecorder getMetrics() {
        return metrics;
    }

    public ExtensionDiagnosticsService getDiagnosticsService() {
        return diagnosticsService;
    }

    public ExtensionDependencyResolver.ResolutionResult getLastResolutionResult() {
        return lastResolutionResult.get();
    }

    public ExtensionLifecycleController getLifecycleController() {
        return lifecycleController;
    }

    void awaitPendingSyncTasks() throws Exception {
        CompletableFuture.runAsync(() -> {}, syncDispatchExecutor).get(2, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Closes bootstrap registration, validates compatibility and dependencies, and enables
     * all eligible extensions in deterministic topological dependency order.
     * Should be invoked during {@code MineBridgePlugin#onEnable()}.
     */
    public void enableExtensions() {
        synchronized (initLock) {
            if (shutdownExecuted.get() || initialExtensionsEnabled.get()) {
                return;
            }
        }
        bootstrap.close();
        List<MineBridgeBootstrap.Registration> registrations = bootstrap.getRegistrations();
        ExtensionDependencyResolver.ResolutionResult resolution =
                dependencyResolver.resolve(registrations, SUPPORTED_API_VERSION);
        lastResolutionResult.set(resolution);

        for (ExtensionDependencyResolver.ExtensionResolutionStatus status : resolution.statuses().values()) {
            String extId = status.extensionId();
            for (String warning : status.warnings()) {
                warnLogger.accept("[extensionId=" + extId + "] " + warning);
            }
            if (!status.eligibleForEnable()) {
                healthMonitor.recordEnableFailure(extId);
                metrics.recordLifecycleFailure(extId);
                for (String error : status.errors()) {
                    warnLogger.accept("[extensionId=" + extId + "] " + error);
                }
            }
        }

        Set<String> failedDuringEnable = new LinkedHashSet<>();
        for (MineBridgeBootstrap.Registration reg : resolution.enableOrder()) {
            ExtensionDescriptor descriptor = reg.getDescriptor();
            String extId = descriptor.getId();

            String failedReq = findFailedRequiredDependency(descriptor, failedDuringEnable);
            if (failedReq != null) {
                failedDuringEnable.add(extId);
                healthMonitor.recordEnableFailure(extId);
                metrics.recordLifecycleFailure(extId);
                String msg = "Required dependency '" + failedReq + "' failed to enable";
                runtimeErrorsByExt.computeIfAbsent(extId, ignored -> Collections.synchronizedList(new ArrayList<>()))
                        .add(msg);
                warnLogger.accept("[extensionId=" + extId + "] " + msg);
                continue;
            }

            if (!enableSingleExtension(reg)) {
                failedDuringEnable.add(extId);
            }
        }

        synchronized (initLock) {
            initialExtensionsEnabled.set(true);
            tryCompleteSyncInitLocked();
        }
    }

    /**
     * Reloads all enabled extensions inside atomic registry reload transactions.
     */
    public void reloadExtensions() {
        reloadExtensionsWithFailures();
    }

    /**
     * Reloads all enabled extensions inside atomic registry reload transactions and
     * returns the IDs of any extensions whose reload failed (and were rolled back).
     */
    public List<String> reloadExtensionsWithFailures() {
        if (shutdownExecuted.get()) {
            return List.of();
        }
        List<String> snapshotOrder;
        synchronized (extensionOrder) {
            snapshotOrder = new ArrayList<>(extensionOrder);
        }
        List<String> failed = new ArrayList<>();
        for (String extId : snapshotOrder) {
            if (shutdownExecuted.get()) {
                break;
            }
            ExtensionLifecycleController.LifecycleOperationResult res = lifecycleController.reload(extId);
            if (!res.isSuccess()) {
                failed.add(extId);
            }
        }
        return List.copyOf(failed);
    }

    boolean enableSingleExtension(MineBridgeBootstrap.Registration reg) {
        ExtensionDescriptor descriptor = reg.getDescriptor();
        String extId = descriptor.getId();
        ExtensionDispatchGate gate = dispatcher.getOrCreateGate(extId);
        long generation = registry.beginEnable(extId);
        componentRegistry.beginEnable(extId, generation);
        SlashCommandRegistrar registrar = reg.getRequiredCapabilities().contains(MineBridgeCapability.SLASH_COMMANDS)
                ? registry.createRegistrar(extId)
                : null;
        ComponentRegistrar componentRegistrar =
                reg.getRequiredCapabilities().contains(MineBridgeCapability.INTERACTIVE_COMPONENTS)
                        ? componentRegistry.createRegistrar(extId)
                        : null;
        DiscordRoleService extRoleService =
                reg.getRequiredCapabilities().contains(MineBridgeCapability.ROLE_MANAGEMENT)
                        ? roleService
                        : null;
        DiscordGuildEventRegistrar extGuildEvents =
                reg.getRequiredCapabilities().contains(MineBridgeCapability.GUILD_MODERATION)
                        ? guildEventHub.createRegistrar(extId)
                        : null;
        DiscordDirectMessageService extDirectMessages =
                reg.getRequiredCapabilities().contains(MineBridgeCapability.DIRECT_MESSAGES)
                        ? directMessageService
                        : null;
        CoreExtensionContext context = createExtensionContext(
                descriptor, registrar, componentRegistrar,
                extRoleService, extGuildEvents, extDirectMessages);
        ManagedExtension managed = new ManagedExtension(reg, context, gate);

        try {
            reg.getExtension().onExtensionEnable(context);
            registry.commitEnable(extId);
            componentRegistry.commitEnable(extId);
            gate.enable(generation);
            healthMonitor.recordEnableSuccess(extId);
            managed.enabled = true;
            managedExtensions.put(extId, managed);
            synchronized (extensionOrder) {
                if (!extensionOrder.contains(extId)) {
                    extensionOrder.add(extId);
                }
            }
            infoLogger.accept("Enabled MineBridge extension '" + extId + "' v" + descriptor.getVersion());
            return true;
        } catch (Throwable t) {
            registry.rollbackEnable(extId);
            componentRegistry.rollbackEnable(extId);
            gate.markDisabled();
            healthMonitor.recordEnableFailure(extId);
            metrics.recordLifecycleFailure(extId);
            runtimeErrorsByExt.computeIfAbsent(extId, ignored -> Collections.synchronizedList(new ArrayList<>()))
                    .add("Enable failed: " + t.getClass().getSimpleName()
                            + (t.getMessage() != null ? ": " + t.getMessage() : ""));
            // One extension's startup failure is isolated, but the failure itself must be
            // reported with extension identity and its full stack trace, not just the message.
            reportLifecycleFailure(extId, "enable", generation, t);
            return false;
        }
    }

    boolean reloadSingleExtension(String extId) {
        ManagedExtension managed = managedExtensions.get(extId);
        if (managed == null || !managed.enabled || shutdownExecuted.get()) {
            return false;
        }
        long previousGeneration = managed.gate.getCurrentGeneration();
        long nextGeneration = registry.beginReload(extId);
        componentRegistry.beginReload(extId, nextGeneration);
        guildEventHub.beginReload(extId);
        managed.gate.beginReload(nextGeneration);
        try {
            managed.registration.getExtension().onExtensionReload(managed.context);
            registry.commitReload(extId);
            componentRegistry.commitReload(extId);
            guildEventHub.commitReload(extId);
            managed.gate.finishReload();
            healthMonitor.recordReloadSuccess(extId);
            runtimeErrorsByExt.remove(extId);
            return true;
        } catch (Throwable t) {
            registry.rollbackReload(extId);
            componentRegistry.rollbackReload(extId);
            guildEventHub.rollbackReload(extId);
            managed.gate.rollbackReload(previousGeneration);
            healthMonitor.recordReloadFailureWithRollback(extId);
            metrics.recordLifecycleFailure(extId);
            runtimeErrorsByExt.computeIfAbsent(extId, ignored -> Collections.synchronizedList(new ArrayList<>()))
                    .add("Reload failed: " + t.getClass().getSimpleName()
                            + (t.getMessage() != null ? ": " + t.getMessage() : ""));
            reportLifecycleFailure(extId, "reload; rolled back", nextGeneration, t);
            return false;
        }
    }

    boolean completeSingleExtensionDisable(String extId) {
        ManagedExtension managed = managedExtensions.remove(extId);
        synchronized (extensionOrder) {
            extensionOrder.remove(extId);
        }
        boolean clean = true;
        if (managed != null && managed.enabled) {
            managed.enabled = false;
            guildEventHub.clearExtension(extId);
            try {
                managed.registration.getExtension().onExtensionDisable();
            } catch (Throwable t) {
                clean = false;
                metrics.recordLifecycleFailure(extId);
                runtimeErrorsByExt.computeIfAbsent(extId, ignored -> Collections.synchronizedList(new ArrayList<>()))
                        .add("Disable failed: " + t.getClass().getSimpleName()
                                + (t.getMessage() != null ? ": " + t.getMessage() : ""));
                reportLifecycleFailure(extId, "disable", managed.gate.getCurrentGeneration(), t);
            }
        }
        registry.disableExtension(extId);
        componentRegistry.disableExtension(extId);
        ExtensionDispatchGate gate = managed != null ? managed.gate : dispatcher.getGates().get(extId);
        if (gate != null) {
            gate.markDisabled();
        }
        healthMonitor.recordDisable(extId);
        return clean;
    }

    boolean isShutdownStarted() {
        return shutdownExecuted.get();
    }

    MineBridgeBootstrap.Registration findRegistration(String extensionId) {
        for (MineBridgeBootstrap.Registration reg : bootstrap.getRegistrations()) {
            if (reg.getDescriptor().getId().equals(extensionId)) {
                return reg;
            }
        }
        return null;
    }

    List<MineBridgeBootstrap.Registration> getBootstrapRegistrations() {
        return bootstrap.getRegistrations();
    }

    boolean isExtensionEnabled(String extensionId) {
        ManagedExtension managed = managedExtensions.get(extensionId);
        return managed != null && managed.enabled;
    }

    List<String> getEnabledExtensionOrderSnapshot() {
        synchronized (extensionOrder) {
            return List.copyOf(extensionOrder);
        }
    }

    ExtensionDispatchGate getGateIfManaged(String extensionId) {
        ManagedExtension managed = managedExtensions.get(extensionId);
        return managed != null ? managed.gate : null;
    }

    long getShutdownGracePeriodNanos() {
        return shutdownGracePeriodNanos;
    }

    Executor getLifecycleAsyncExecutor() {
        return syncDispatchExecutor;
    }

    ExtensionDependencyResolver.ResolutionResult refreshResolutionSnapshot() {
        ExtensionDependencyResolver.ResolutionResult resolution =
                dependencyResolver.resolve(bootstrap.getRegistrations(), SUPPORTED_API_VERSION);
        lastResolutionResult.set(resolution);
        return resolution;
    }

    void clearRuntimeErrors(String extensionId) {
        runtimeErrorsByExt.remove(extensionId);
    }

    List<String> getRuntimeErrors(String extensionId) {
        return List.copyOf(runtimeErrorsByExt.getOrDefault(extensionId, List.of()));
    }

    public void clearActiveJda() {
        activeJda.set(null);
    }

    /**
     * Notifies the command subsystem that JDA has become ready with connected guilds.
     * Synchronization starts only once both JDA is ready and all initial extensions are enabled.
     */
    public void onJdaReady(JDA jda) {
        if (jda == null || shutdownExecuted.get()) {
            return;
        }
        activeJda.set(jda);
        Set<Long> guildIds = new LinkedHashSet<>();
        for (Guild guild : jda.getGuilds()) {
            guildIds.add(guild.getIdLong());
        }
        onJdaReadyWithGuildIds(guildIds);
    }

    public void onJdaReadyWithGuildIds(Set<Long> connectedGuildIds) {
        if (shutdownExecuted.get()) {
            return;
        }
        Set<Long> copy = connectedGuildIds != null ? Set.copyOf(connectedGuildIds) : Set.of();
        synchronized (initLock) {
            if (syncInitialized.get()) {
                syncCoordinator.reconcileAfterSessionRecreate();
                return;
            }
            pendingGuildIds.set(copy);
            tryCompleteSyncInitLocked();
        }
    }

    private void tryCompleteSyncInitLocked() {
        Set<Long> guilds = pendingGuildIds.get();
        if (initialExtensionsEnabled.get() && guilds != null && syncInitialized.compareAndSet(false, true)) {
            syncCoordinator.markInitializationComplete(guilds);
        }
    }

    /**
     * Executes the approved 8-step shutdown sequence once.
     */
    public Map<String, Integer> shutdown(Runnable jdaShutdownAction) {
        if (!shutdownExecuted.compareAndSet(false, true)) {
            return Map.of();
        }
        bootstrap.close();
        List<String> orderSnapshot;
        synchronized (extensionOrder) {
            orderSnapshot = new ArrayList<>(extensionOrder);
            Collections.reverse(orderSnapshot);
        }
        Map<String, ExtensionDispatchGate> gatesSnapshot = new LinkedHashMap<>();
        for (Map.Entry<String, ManagedExtension> entry : managedExtensions.entrySet()) {
            gatesSnapshot.put(entry.getKey(), entry.getValue().gate);
        }

        CoreShutdownCoordinator coordinator = new CoreShutdownCoordinator(
                registry,
                syncCoordinator,
                gatesSnapshot,
                healthMonitor,
                metrics,
                List.of(slashExecutor, autocompleteExecutor, timeoutScheduler, syncRetryExecutor, syncDispatchExecutor),
                jdaShutdownAction != null ? jdaShutdownAction : () -> {},
                shutdownGracePeriodNanos,
                nanoTimeSource,
                warnLogger);
        coordinator.setComponentRegistry(componentRegistry);

        Map<String, Integer> result = coordinator.shutdown(
                orderSnapshot,
                extId -> {
                    ManagedExtension managed = managedExtensions.get(extId);
                    if (managed != null && managed.enabled) {
                        managed.enabled = false;
                        guildEventHub.clearExtension(extId);
                        managed.registration.getExtension().onExtensionDisable();
                    }
                },
                dispatcher::detachAndCancelStragglers);
        guildEventHub.shutdown();
        return result;
    }

    private static String findFailedRequiredDependency(
            ExtensionDescriptor descriptor, Set<String> failedDuringEnable) {
        for (ExtensionDependency dep : descriptor.getDependencies()) {
            if (dep.isRequired() && failedDuringEnable.contains(dep.extensionId())) {
                return dep.extensionId();
            }
        }
        return null;
    }

    private CoreExtensionContext createExtensionContext(
            ExtensionDescriptor descriptor,
            SlashCommandRegistrar registrar,
            ComponentRegistrar componentRegistrar,
            DiscordRoleService roleService,
            DiscordGuildEventRegistrar guildEvents,
            DiscordDirectMessageService directMessages) {
        Path extDir = extensionsRootDir.resolve(descriptor.getId());
        Logger extLogger = Logger.getLogger(parentLogger.getName() + "." + descriptor.getId());
        return new CoreExtensionContext(
                api, descriptor, extDir, extLogger, registrar, componentRegistrar,
                roleService, guildEvents, directMessages);
    }

    /**
     * Builds a daemon thread factory whose threads report any uncaught asynchronous failure
     * at a single Core boundary. Without this, an exception escaping a submitted task would
     * be lost to the default uncaught handler.
     */
    private static ThreadFactory daemonFactory(
            String prefix, AtomicInteger counter, Consumer<Throwable> uncaughtReporter) {
        return runnable -> {
            Thread t = new Thread(runnable, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((thread, error) -> uncaughtReporter.accept(error));
            return t;
        };
    }

    /**
     * Reports an exception that escaped a Core-executed task. The full stack trace is
     * retained because an uncaught asynchronous failure is never an expected outcome.
     */
    private void reportUncaughtThreadFailure(Throwable error) {
        if (error == null) {
            warnLogger.accept("[stage=ASYNC category=CORE_INTERNAL_ERROR] Uncaught task failure"
                    + " with no throwable");
            return;
        }
        warnLogger.accept("[stage=ASYNC category=CORE_INTERNAL_ERROR] Uncaught task failure: "
                + DiagnosticContext.redactedStackTrace(error));
    }

    private static final class ManagedExtension {
        private final MineBridgeBootstrap.Registration registration;
        private final CoreExtensionContext context;
        private final ExtensionDispatchGate gate;
        private volatile boolean enabled;

        private ManagedExtension(
                MineBridgeBootstrap.Registration registration,
                CoreExtensionContext context,
                ExtensionDispatchGate gate) {
            this.registration = registration;
            this.context = context;
            this.gate = gate;
        }
    }

    private final class ObservabilityDispatchObserver implements InteractionDispatcher.DispatchObserver {
        @Override
        public void onDedupExhausted(boolean autocomplete) {
            metrics.recordDedupExhausted();
            warnLogger.accept("Interaction deduplication capacity exhausted (autocomplete=" + autocomplete + ")");
        }

        @Override
        public void onRejected(String extensionId, boolean autocomplete, ExtensionDispatchGate.RejectionReason reason) {
            metrics.recordDispatchRejected(reason);
        }

        @Override
        public void onHandlerSuccess(String extensionId, boolean autocomplete, long durationNanos) {
            healthMonitor.recordHandlerSuccess(extensionId);
        }

        @Override
        public void onHandlerFailure(String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
            healthMonitor.recordHandlerFailure(extensionId);
            metrics.recordHandlerFailure(extensionId);
            reportFailure(extensionId, autocomplete, error, durationNanos);
        }

        @Override
        public void onHandlerTimeout(String extensionId, boolean autocomplete, long durationNanos) {
            healthMonitor.recordHandlerFailure(extensionId);
            metrics.recordHandlerTimeout(extensionId);
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L,
                    "Handler timed out after " + TimeUnit.NANOSECONDS.toMillis(durationNanos)
                    + "ms [category=" + InteractionFailureClassifier.Category.HANDLER_TIMEOUT
                    + "]"));
        }

        @Override
        public void onAckAssuranceUsed(String extensionId, boolean autocomplete) {
            // The extension's handler missed Discord's deadline; Core preserved the
            // interaction. Report it once so operators can identify slow handlers.
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L,
                    "Handler did not acknowledge within Discord's deadline; Core deferred"
                    + " as ephemeral to prevent Discord 10062 [stage=SAFETY_DEFER"
                    + " category=HANDLER_TIMEOUT]"));
        }

        @Override
        public void onAckAssuranceDeadlineElapsed(String extensionId, boolean autocomplete) {
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L,
                    "Interaction deadline elapsed before the handler acknowledged; it is"
                    + " no longer deliverable [stage=SAFETY_DEFER"
                    + " category=INTERACTION_EXPIRED]"));
        }

        @Override
        public void onDeliveryFailure(String extensionId, boolean autocomplete, InteractionFailureReason reason) {
            metrics.recordDeliveryFailure(extensionId, reason);
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L,
                    "Interaction delivery failed [category="
                    + InteractionFailureClassifier.categoryOfReason(reason) + "]"));
        }

        private void reportFailure(
                String extensionId, boolean autocomplete, Throwable error, long durationNanos) {
            InteractionFailureClassifier.Category category =
                    InteractionFailureClassifier.categoryOf(error);
            StringBuilder context = new StringBuilder();
            context.append("stage=").append(autocomplete ? "AUTOCOMPLETE" : "SLASH");
            context.append(" elapsedMs=").append(TimeUnit.NANOSECONDS.toMillis(durationNanos));
            context.append(" category=").append(category);

            if (InteractionFailureClassifier.retainsStackTrace(category)) {
                // Unexpected/internal failures must keep their stack trace for diagnosis.
                if (error != null) {
                    parentLogger.log(
                            java.util.logging.Level.WARNING,
                            DiagnosticContext.formatInteraction(
                                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                                    ScopeKey.global(), 0L, "Handler failure: " + context),
                            error);
                } else {
                    warnLogger.accept(DiagnosticContext.formatInteraction(
                            0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                            ScopeKey.global(), 0L, "Handler failure: " + context));
                }
                return;
            }

            String message = error != null ? error.getClass().getSimpleName()
                    + ": " + DiagnosticContext.redact(error.getMessage()) : "unknown error";
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L, "Handler failure: " + message + " " + context));
        }
    }

    /**
     * Reports an extension lifecycle failure at a single boundary with its stack trace and
     * safe diagnostic context. Nothing sensitive is logged.
     */
    private void reportLifecycleFailure(
            String extensionId, String phase, long generation, Throwable error) {
        String context = "[extensionId=" + extensionId + " gen=" + generation
                + " stage=LIFECYCLE category=EXTENSION_FAILURE phase=" + phase + "]";
        if (error != null) {
            parentLogger.log(
                    java.util.logging.Level.WARNING,
                    context + " Failed to " + phase + " extension",
                    error);
        } else {
            warnLogger.accept(context + " Failed to " + phase + " extension (no throwable)");
        }
    }

    private final class CoreExtensionLifecycleService implements ExtensionLifecycleService {
        @Override
        public LifecycleState getLifecycleState(String extensionId) {
            Objects.requireNonNull(extensionId, "extensionId must not be null");
            if (findRegistration(extensionId) == null) {
                return LifecycleState.UNKNOWN;
            }
            ExtensionDispatchGate gate = getGateIfManaged(extensionId);
            if (gate == null) {
                gate = dispatcher.getGates().get(extensionId);
            }
            if (gate == null) {
                return isExtensionEnabled(extensionId)
                        ? LifecycleState.ENABLED
                        : LifecycleState.NOT_ENABLED;
            }
            return switch (gate.getState()) {
                case ENABLED -> LifecycleState.ENABLED;
                case RELOADING -> LifecycleState.RELOADING;
                case DISABLING -> LifecycleState.DISABLING;
                case DISABLED -> LifecycleState.DISABLED;
            };
        }

        @Override
        public ReloadResult reloadExtension(String extensionId) {
            Objects.requireNonNull(extensionId, "extensionId must not be null");
            ExtensionLifecycleController.LifecycleOperationResult op =
                    lifecycleController.reload(extensionId);
            ReloadStatus status = switch (op.status()) {
                case SUCCESS -> ReloadStatus.SUCCESS;
                case NOT_FOUND -> ReloadStatus.NOT_FOUND;
                case INVALID_STATE -> ReloadStatus.INVALID_STATE;
                case CONFLICTING_OPERATION -> ReloadStatus.CONFLICTING_OPERATION;
                case SHUTDOWN_IN_PROGRESS -> ReloadStatus.SHUTDOWN_IN_PROGRESS;
                case API_INCOMPATIBLE, DEPENDENCY_CONFLICT, DEPENDENCY_UNAVAILABLE,
                     CALLBACK_FAILED, PARTIAL_FAILURE -> ReloadStatus.FAILED;
            };
            return new ReloadResult(status, op.targetExtensionId(), op.message());
        }
    }

    private static final class CoreMineBridgeAPI implements MineBridgeAPI {
        private final String coreVersion;
        private final Supplier<IntegrationMode> modeSupplier;
        private final ExtensionLifecycleService lifecycleService;

        private CoreMineBridgeAPI(
                String coreVersion,
                Supplier<IntegrationMode> modeSupplier,
                ExtensionLifecycleService lifecycleService) {
            this.coreVersion = Objects.requireNonNull(coreVersion, "coreVersion must not be null");
            this.modeSupplier = Objects.requireNonNull(modeSupplier, "modeSupplier must not be null");
            this.lifecycleService = Objects.requireNonNull(lifecycleService, "lifecycleService must not be null");
        }

        @Override
        public ApiVersion getApiVersion() {
            return SUPPORTED_API_VERSION;
        }

        @Override
        public String getCoreVersion() {
            return coreVersion;
        }

        @Override
        public IntegrationMode getIntegrationMode() {
            IntegrationMode mode = modeSupplier.get();
            return mode != null ? mode : IntegrationMode.BOT;
        }

        @Override
        public ExtensionLifecycleService getExtensionLifecycleService() {
            return lifecycleService;
        }
    }

    private static final class CoreMineBridgeBootstrap implements MineBridgeBootstrap {
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final Map<String, Registration> registrations = new LinkedHashMap<>();

        @Override
        public boolean isOpen() {
            return open.get();
        }

        @Override
        public synchronized Registration register(
                ExtensionDescriptor descriptor,
                MineBridgeExtension extension,
                Collection<MineBridgeCapability> requiredCapabilities) {
            Objects.requireNonNull(descriptor, "descriptor must not be null");
            Objects.requireNonNull(extension, "extension must not be null");
            Objects.requireNonNull(requiredCapabilities, "requiredCapabilities must not be null");
            if (!open.get()) {
                throw new IllegalStateException("MineBridgeBootstrap registration is closed");
            }
            if (registrations.containsKey(descriptor.getId())) {
                throw new IllegalStateException(
                        "Extension '" + descriptor.getId() + "' is already registered");
            }
            Registration registration = Registration.of(descriptor, extension, requiredCapabilities);
            registrations.put(descriptor.getId(), registration);
            return registration;
        }

        synchronized List<Registration> getRegistrations() {
            return List.copyOf(registrations.values());
        }

        void close() {
            open.set(false);
        }
    }

    private static final class CoreExtensionContext implements MineBridgeExtensionContext {
        private final MineBridgeAPI api;
        private final ExtensionDescriptor descriptor;
        private final Path dataDirectory;
        private final Logger logger;
        private final SlashCommandRegistrar registrar;
        private final ComponentRegistrar componentRegistrar;
        private final DiscordRoleService roleService;
        private final DiscordGuildEventRegistrar guildEvents;
        private final DiscordDirectMessageService directMessages;

        private CoreExtensionContext(
                MineBridgeAPI api,
                ExtensionDescriptor descriptor,
                Path dataDirectory,
                Logger logger,
                SlashCommandRegistrar registrar,
                ComponentRegistrar componentRegistrar,
                DiscordRoleService roleService,
                DiscordGuildEventRegistrar guildEvents,
                DiscordDirectMessageService directMessages) {
            this.api = api;
            this.descriptor = descriptor;
            this.dataDirectory = dataDirectory;
            this.logger = logger;
            this.registrar = registrar;
            this.componentRegistrar = componentRegistrar;
            this.roleService = roleService;
            this.guildEvents = guildEvents;
            this.directMessages = directMessages;
        }

        @Override
        public MineBridgeAPI getApi() {
            return api;
        }

        @Override
        public ExtensionDescriptor getDescriptor() {
            return descriptor;
        }

        @Override
        public Path getDataDirectory() {
            return dataDirectory;
        }

        @Override
        public Logger getLogger() {
            return logger;
        }

        @Override
        public SlashCommandRegistrar getSlashCommands() {
            if (registrar == null) {
                throw new IllegalStateException(
                        "Extension '" + descriptor.getId() + "' did not declare SLASH_COMMANDS capability");
            }
            return registrar;
        }

        @Override
        public ComponentRegistrar getComponents() {
            if (componentRegistrar == null) {
                throw new IllegalStateException(
                        "Extension '" + descriptor.getId() + "' did not declare INTERACTIVE_COMPONENTS capability");
            }
            return componentRegistrar;
        }

        @Override
        public DiscordRoleService getRoleService() {
            if (roleService == null) {
                throw new IllegalStateException(
                        "Extension '" + descriptor.getId() + "' did not declare ROLE_MANAGEMENT capability");
            }
            return roleService;
        }

        @Override
        public DiscordGuildEventRegistrar getGuildEvents() {
            if (guildEvents == null) {
                throw new IllegalStateException(
                        "Extension '" + descriptor.getId() + "' did not declare GUILD_MODERATION capability");
            }
            return guildEvents;
        }

        @Override
        public DiscordDirectMessageService getDirectMessages() {
            if (directMessages == null) {
                throw new IllegalStateException(
                        "Extension '" + descriptor.getId() + "' did not declare DIRECT_MESSAGES capability");
            }
            return directMessages;
        }
    }
}
