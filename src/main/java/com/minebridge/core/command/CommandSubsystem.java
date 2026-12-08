package com.minebridge.core.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.MineBridgeAPI;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.SlashCommandRegistrar;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.component.ComponentRouter;
import com.minebridge.core.command.component.CoreComponentRegistry;
import com.minebridge.core.command.dispatch.CommandRouter;
import com.minebridge.core.command.dispatch.DiscordInteractionListener;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.dispatch.InteractionDeduplicator;
import com.minebridge.core.command.dispatch.InteractionDispatcher;
import com.minebridge.core.command.resilience.CoreMetricsRecorder;
import com.minebridge.core.command.resilience.CoreShutdownCoordinator;
import com.minebridge.core.command.resilience.DiagnosticContext;
import com.minebridge.core.command.resilience.DiscordRecoveryListener;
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

    public static final ApiVersion SUPPORTED_API_VERSION = new ApiVersion(1, 0, 0);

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

        this.api = new CoreMineBridgeAPI(coreVersion, modeSupplier);
        this.bootstrap = new CoreMineBridgeBootstrap();

        this.router = new CommandRouter();
        this.metrics = new CoreMetricsRecorder();
        this.healthMonitor = new ExtensionHealthMonitor(this.warnLogger);

        this.syncRetryExecutor = Executors.newSingleThreadScheduledExecutor(daemonFactory("MineBridge-SyncRetry"));
        this.syncDispatchExecutor = Executors.newSingleThreadExecutor(daemonFactory("MineBridge-SyncDispatch"));
        this.slashExecutor = Executors.newCachedThreadPool(daemonFactory("MineBridge-Slash"));
        this.autocompleteExecutor = Executors.newCachedThreadPool(daemonFactory("MineBridge-Autocomplete"));
        this.timeoutScheduler = Executors.newSingleThreadScheduledExecutor(daemonFactory("MineBridge-Timeout"));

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

    void awaitPendingSyncTasks() throws Exception {
        CompletableFuture.runAsync(() -> {}, syncDispatchExecutor).get(2, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Closes bootstrap registration and enables all compatible registered extensions.
     * Should be invoked during {@code MineBridgePlugin#onEnable()}.
     */
    public void enableExtensions() {
        bootstrap.close();
        List<MineBridgeBootstrap.Registration> registrations = bootstrap.getRegistrations();
        for (MineBridgeBootstrap.Registration reg : registrations) {
            ExtensionDescriptor descriptor = reg.getDescriptor();
            String extId = descriptor.getId();
            if (!SUPPORTED_API_VERSION.isCompatibleWith(descriptor.getMinimumApiVersion())) {
                healthMonitor.recordEnableFailure(extId);
                metrics.recordLifecycleFailure(extId);
                warnLogger.accept("[extensionId=" + extId + "] Incompatible minimum API version "
                        + descriptor.getMinimumApiVersion() + " (core supports " + SUPPORTED_API_VERSION + ")");
                continue;
            }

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
            CoreExtensionContext context = createExtensionContext(descriptor, registrar, componentRegistrar);
            ManagedExtension managed = new ManagedExtension(reg, context, gate);

            try {
                reg.getExtension().onExtensionEnable(context);
                registry.commitEnable(extId);
                componentRegistry.commitEnable(extId);
                gate.enable(generation);
                healthMonitor.recordEnableSuccess(extId);
                managed.enabled = true;
                managedExtensions.put(extId, managed);
                extensionOrder.add(extId);
                infoLogger.accept("Enabled MineBridge extension '" + extId + "' v" + descriptor.getVersion());
            } catch (Throwable t) {
                registry.rollbackEnable(extId);
                componentRegistry.rollbackEnable(extId);
                gate.markDisabled();
                healthMonitor.recordEnableFailure(extId);
                metrics.recordLifecycleFailure(extId);
                warnLogger.accept("[extensionId=" + extId + " gen=" + generation
                        + "] Failed to enable extension: " + DiagnosticContext.redact(t.getMessage()));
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
        List<String> snapshotOrder;
        synchronized (extensionOrder) {
            snapshotOrder = new ArrayList<>(extensionOrder);
        }
        for (String extId : snapshotOrder) {
            ManagedExtension managed = managedExtensions.get(extId);
            if (managed == null || !managed.enabled) {
                continue;
            }
            long nextGeneration = registry.beginReload(extId);
            componentRegistry.beginReload(extId, nextGeneration);
            managed.gate.beginReload(nextGeneration);
            try {
                managed.registration.getExtension().onExtensionReload(managed.context);
                registry.commitReload(extId);
                componentRegistry.commitReload(extId);
                managed.gate.finishReload();
                healthMonitor.recordReloadSuccess(extId);
            } catch (Throwable t) {
                registry.rollbackReload(extId);
                componentRegistry.rollbackReload(extId);
                managed.gate.finishReload();
                healthMonitor.recordReloadFailureWithRollback(extId);
                metrics.recordLifecycleFailure(extId);
                warnLogger.accept("[extensionId=" + extId + " gen=" + nextGeneration
                        + "] Extension reload failed; rolled back: " + DiagnosticContext.redact(t.getMessage()));
            }
        }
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

        return coordinator.shutdown(
                orderSnapshot,
                extId -> {
                    ManagedExtension managed = managedExtensions.get(extId);
                    if (managed != null && managed.enabled) {
                        managed.enabled = false;
                        managed.registration.getExtension().onExtensionDisable();
                    }
                },
                dispatcher::detachAndCancelStragglers);
    }

    private CoreExtensionContext createExtensionContext(
            ExtensionDescriptor descriptor,
            SlashCommandRegistrar registrar,
            ComponentRegistrar componentRegistrar) {
        Path extDir = extensionsRootDir.resolve(descriptor.getId());
        Logger extLogger = Logger.getLogger(parentLogger.getName() + "." + descriptor.getId());
        return new CoreExtensionContext(api, descriptor, extDir, extLogger, registrar, componentRegistrar);
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger(1);
        return runnable -> {
            Thread t = new Thread(runnable, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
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
            String msg = error != null ? error.getMessage() : "unknown error";
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L, "Handler failure: " + msg));
        }

        @Override
        public void onHandlerTimeout(String extensionId, boolean autocomplete, long durationNanos) {
            healthMonitor.recordHandlerFailure(extensionId);
            metrics.recordHandlerTimeout(extensionId);
            warnLogger.accept(DiagnosticContext.formatInteraction(
                    0L, extensionId, autocomplete ? "<autocomplete>" : "<slash>",
                    ScopeKey.global(), 0L, "Handler timed out after " + durationNanos + "ns"));
        }

        @Override
        public void onDeliveryFailure(String extensionId, boolean autocomplete, InteractionFailureReason reason) {
            metrics.recordDeliveryFailure(extensionId, reason);
        }
    }

    private static final class CoreMineBridgeAPI implements MineBridgeAPI {
        private final String coreVersion;
        private final Supplier<IntegrationMode> modeSupplier;

        private CoreMineBridgeAPI(String coreVersion, Supplier<IntegrationMode> modeSupplier) {
            this.coreVersion = Objects.requireNonNull(coreVersion, "coreVersion must not be null");
            this.modeSupplier = Objects.requireNonNull(modeSupplier, "modeSupplier must not be null");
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

        private CoreExtensionContext(
                MineBridgeAPI api,
                ExtensionDescriptor descriptor,
                Path dataDirectory,
                Logger logger,
                SlashCommandRegistrar registrar,
                ComponentRegistrar componentRegistrar) {
            this.api = api;
            this.descriptor = descriptor;
            this.dataDirectory = dataDirectory;
            this.logger = logger;
            this.registrar = registrar;
            this.componentRegistrar = componentRegistrar;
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
    }
}
