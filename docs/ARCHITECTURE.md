# MineBridge Architecture & Extension Integration (v1.5.0)

MineBridge v1.5.0 connects `MineBridge-Core` with `MineBridge-API` (`com.minebridge:minebridge-api:1.0.0`), enabling external Bukkit extension plugins to register Discord slash commands, autocomplete handlers, and interactive components safely across relocated dependencies.

## 1. Module & Packaging Topology

- **Composite Build (`settings.gradle`)**: `includeBuild('../MineBridge API')` supplies `com.minebridge:minebridge-api:1.0.0`.
- **Unrelocated Public API**: `com.minebridge.api.*` is packaged unrelocated inside `MineBridge-1.5.0.jar` so extension plugins (`depend: [MineBridge]` in `plugin.yml`) share canonical API types via Bukkit/Paper's `PluginClassLoader`.
- **Relocated Internal Runtime (`com.minebridge.libs.*`)**: JDA `5.6.1`, Jackson `2.18.3`, OkHttp `4.12.0`, Okio `3.6.0`, Trove4j, Commons Collections4, NV WebSocket Client, Kotlin stdlib, JetBrains/IntelliJ annotations, and SLF4J `2.0.17` are relocated to prevent classpath collisions.

## 2. ServicesManager Bootstrap & Lifecycle (`MineBridgePlugin`)

1. **`onLoad()`**: Calls `MineBridgeSlf4jProvider.setDelegateLogger(getLogger())` and registers `MineBridgeBootstrap` in Bukkit `ServicesManager`, allowing extensions to declare capabilities before JDA initializes.
2. **`onEnable()`**: Loads the 4-file modular configuration (`config.yml`, `messages.yml`, `events.yml`, `advanced.yml`), starts `LifecycleManager` (`BOT`, `WEBHOOK`, or `HYBRID`), registers `MineBridgeAPI` (`1.0.0`) in `ServicesManager`, binds `DiscordInteractionListener` to JDA, and syncs registered commands when the gateway becomes ready.
3. **`onDisable()`**: Shuts down `UpdateChecker` and `LifecycleManager` cleanly (draining outbound webhook payloads within a bounded 1.5s timeout), unregisters `MineBridgeAPI` and `MineBridgeBootstrap`, shuts down `CommandSubsystem` workers cleanly via `CoreShutdownCoordinator`, and clears the SLF4J delegate logger.

## 3. Command & Component Subsystem (`com.minebridge.core.command`)

- **Command Sync (`sync`)**: `CoreCommandRegistry`, `ScopeSyncCoordinator`, `JdaCommandSyncAdapter`, `SchemaSnapshot`, `ScopeKey`, and `SyncRetryScheduler` manage guild and global Discord command schemas with retry backoff.
- **Interaction Dispatch (`dispatch`)**: `DiscordInteractionListener`, `InteractionDispatcher`, `CommandRouter`, `CoreInteractionResponder`, `CoreAutocompleteResponder`, `InteractionContextMapper`, `InteractionDeduplicator`, `ExtensionDispatchGate`, and `JdaInteractionTransport` handle JDA slash commands and autocomplete with 3-second deferral/cancellation guards and delivery error isolation.
- **Interactive Components (`component`)**: `CoreComponentRegistry`, `ComponentRouter`, `ComponentWireIdCodec`, and `JdaComponentSerializer` route and serialize buttons, select menus, and modals.
- **Resilience (`resilience`)**: `ExtensionHealthMonitor`, `CoreMetricsRecorder`, `CoreShutdownCoordinator`, `DiscordRecoveryListener`, and `DiagnosticContext` track per-extension health and isolate failures.

## 4. SLF4J 2.x → JUL Logging Bridge (`com.minebridge.logging`)

`MineBridgeSlf4jProvider` implements `org.slf4j.spi.SLF4JServiceProvider` (relocated by Shadow to `com.minebridge.libs.slf4j.spi.SLF4JServiceProvider` with its `META-INF/services/` descriptor). It forwards relocated JDA/dependency logs to `JavaPlugin#getLogger()` (`java.util.logging.Logger`) with `{}` formatting, `Throwable` propagation, JUL level filtering, recursion protection, and safe fallback to `Logger.getLogger("MineBridge")` outside active plugin lifecycle. This eliminates startup `SLF4J(W)` provider warnings, `FallbackLogger` `System.err` output, and Paper `Nag author(s)` warnings.
