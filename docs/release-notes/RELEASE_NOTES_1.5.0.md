# MineBridge v1.5.0 Release Notes

**Release Date**: 2026-12-08  
**Artifact**: `MineBridge-1.5.0.jar`  
**Java / Server Baseline**: Java 21 · Spigot API `1.20.6` · Paper `1.20.6` / `1.21.11` Compatible

## Highlights

### 1. MineBridge Extension API & Bootstrap Integration
- Integrated `com.minebridge:minebridge-api:1.0.0` via Gradle composite build (`includeBuild('../MineBridge API')`), bundled unrelocated inside `MineBridge-1.5.0.jar`.
- Registered `MineBridgeBootstrap` (`onLoad()`) and `MineBridgeAPI` (`onEnable()`) in Bukkit `ServicesManager` with clean unregistration and shutdown coordination on `onDisable()`.

### 2. Discord Slash Command, Autocomplete & Component Routing (`com.minebridge.core.command`)
- Added `CommandSubsystem` (`sync`, `dispatch`, `component`, and `resilience` packages) supporting guild and global command synchronization, schema snapshots, and deduplicated retry scheduling.
- Added async interaction dispatch (`DiscordInteractionListener`, `InteractionDispatcher`, `CoreInteractionResponder`, `CoreAutocompleteResponder`) with hardened cancellation and delivery failure handling.
- Added interactive component routing and wire serialization (`CoreComponentRegistry`, `ComponentRouter`, `ComponentWireIdCodec`, `JdaComponentSerializer`).

### 3. SLF4J 2.x → JUL Logging Bridge (`MineBridgeSlf4jProvider`)
- Implemented `MineBridgeSlf4jProvider` and relocated `META-INF/services/com.minebridge.libs.slf4j.spi.SLF4JServiceProvider` so JDA and relocated dependencies log natively through `JavaPlugin#getLogger()`.
- Eliminated `SLF4J(W): No SLF4J providers were found.`, `FallbackLogger` `System.err` printing, and Paper `Nag author(s)` warnings.

### 4. Documentation Reorganization (`docs/`)
- Organized repository documentation under [docs/](../README.md), moving historical `RELEASE_NOTES_*.md` files into [docs/release-notes/](.) and `AGENT.md` into [docs/AGENT.md](../AGENT.md), and added [docs/ARCHITECTURE.md](../ARCHITECTURE.md).
