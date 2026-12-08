Agent.md — MineBridge Engineering & Contributor Guide

Purpose: Authoritative technical reference for engineers and coding agents working on MineBridge (Discord × Minecraft integration plugin, v1.5.0).

1. Project Identity & Toolchain
Artifact: MineBridge-1.5.0.jar (build/libs/MineBridge-1.5.0.jar)
Language / JVM Target: Java 21 (build.gradle:34,40)
Build System: Gradle 8.14.6 (gradle/wrapper/gradle-wrapper.properties) with composite API build includeBuild('../MineBridge API')
Core Dependencies & Plugins:
org.spigotmc:spigot-api:1.20.6-R0.1-SNAPSHOT (build.gradle:20)
com.minebridge:minebridge-api:1.0.0 (bundled unrelocated in Core JAR)
net.dv8tion:JDA:5.6.1 excluding opus-java & tink (build.gradle:22-26)
Shadow plugin com.gradleup.shadow 8.3.6
OWASP Dependency-Check plugin 13.0.0
Plugin Descriptor (src/main/resources/plugin.yml):
version: 1.5.0, api-version: '1.20'
softdepend: [LuckPerms, Vault, Essentials, Multiverse-Core, PlaceholderAPI]
ShadowJAR Relocations (build.gradle:53-63):
Relocated into com.minebridge.libs.*: net.dv8tion, com.fasterxml.jackson, okhttp3, okio, gnu.trove, org.apache.commons.collections4, com.neovisionaries, kotlin, org.jetbrains, org.intellij, org.slf4j.
SLF4J 2.0.17 Logging Bridge: MineBridgeSlf4jProvider + META-INF/services/org.slf4j.spi.SLF4JServiceProvider (relocated to com.minebridge.libs.slf4j.spi.SLF4JServiceProvider) bridges JDA/SLF4J logs into JavaPlugin#getLogger(). Always verify JAR contents after modifying shadowJar rules.
2. Build & Verification Commands
Standard Environments
bash
./gradlew clean shadowJar test
Sandboxed / Offline Environments

If ./gradlew fails because ~/.gradle wrapper locks are read-only or network access is disabled, use the cached Gradle 8.14.6 distribution with a writable -g home and read-only dependency cache:

bash
GRADLE_RO_DEP_CACHE=/home/aridro-chatterjee/.gradle/caches \
  /home/aridro-chatterjee/.gradle/wrapper/dists/gradle-8.14.6-bin/aynuqaj6iwevsbr5c5qdwq08s/gradle-8.14.6/bin/gradle \
  -Dorg.gradle.native=false --offline --no-daemon -g /tmp/gradle_home test --rerun-tasks
Verification Standards
Never claim tests pass without executing ./gradlew test (or shadowJar test) after the final edit and observing 0 failures and 0 skipped tests (577 tests, 577 passed, 0 failed, 0 skipped on v1.5.0).
Pay attention to compiler warnings during compileJava / compileTestJava (e.g., deprecation in UpdateChecker.java, rawtypes/unchecked/serial warnings in tests).
3. Repository & Package Layout

Codebase scale (baseline v1.4.1): 68 main Java files (12,797 LOC), 73 test files (13,885 LOC), 6 YAML resource files.

Package	Files	Responsibilities
com.minebridge	MineBridgePlugin	Bukkit plugin entry point, async outgoing poll (runTaskTimerAsynchronously(20L, 5L)), dependency wiring
com.minebridge.lifecycle	LifecycleManager	Startup sequence, config reload orchestration, Discord/notifier lifecycle, clean shutdown
com.minebridge.branding	StartupBanner	ASCII console startup banner via plugin logger
com.minebridge.update	UpdateChecker	Async release update checking (MineBridge-UpdateChecker daemon executor), admin join notifications
com.minebridge.command	MineBridgeCommand, MineBridgeCommandPolicy, MineBridgeStatus, ServerInfoFormatter	/minebridge command execution, subcommand permissions, runtime diagnostics
com.minebridge.config	ConfigManager, ConfigDefaults, ConfigLoader, ConfigSnapshot, ConfigValidator, ConfigMigrationManager	4-file modular config loading, validation, typed immutable snapshots, migration (CURRENT_MIGRATION_VERSION = 1)
com.minebridge.discord	DiscordService, WebhookService, ActiveClientSnapshot, BlockingMessageQueue, DiscordDiagnosticFormatter, DiscordEmbedFactory, DiscordEventDeduplicator, DiscordEventNotifier, DiscordEventsPolicy, DiscordGatewayListener, DiscordMessageFilter, DiscordMessageListener, DiscordToMinecraftFormatter, InboundMessageProcessor, InboundRateLimiter, IntegrationMode, MinecraftToDiscordFormatter, OutboundSendGate, RateLimitedDiagnostics, RelayMessageFormatter, ReloadRequestGate, ReloadResult, SkinAvatarService, SlidingWindowDeduplicator, WebhookMessageSplitter	Dual delivery (BOT / WEBHOOK), JDA lifecycle, webhook HTTP queue & splitting, inbound/outbound formatting, rate limiting, deduplication, Crafatar avatar URL resolution & caching
com.minebridge.listener	ChatClassifier, ChatDeduplicator, ChatListener, PaperChatBridge, PlayerEventClassifier, PlayerEventListener	Chat capture (Spigot + Paper async bridge), join/first-join/leave classification & deduplication
com.minebridge.death	DeathCategory, DeathContext, DeathListener, DeathMessageClassifier, DeathMessageFormatter, DeathMessageManager, DeathMessagePolicy, DiscordDeathNotifier	Death event classification, formatting, and Discord dispatch
com.minebridge.achievement	AdvancementAnnouncementDeduplicator, AdvancementAnnouncementManager, AdvancementAnnouncementPolicy, AdvancementCategory, AdvancementClassifier, AdvancementContext, AdvancementListener, AdvancementMessageFormatter	Advancement/challenge classification, cooldown/dedup, formatting
com.minebridge.hook	ChatMetadataService, EssentialsHook, HookUtil, LuckPermsHook, MultiverseHook, PlaceholderApiHook, VaultHook	Optional soft-depend integrations for prefixes, vanish, AFK/mute, world aliases, placeholders
com.minebridge.core.command	CommandSubsystem, sync, dispatch, component, resilience	Extension API bootstrap, Discord slash/autocomplete/component routing, schema sync, fault isolation & shutdown
com.minebridge.logging	MineBridgeSlf4jProvider	Relocated SLF4J 2.x to JUL logger bridge into JavaPlugin#getLogger()
src/main/resources/	config.yml, messages.yml, events.yml, advanced.yml, legacy-config.yml, plugin.yml, META-INF/services/	Default modular configuration files, legacy migration reference, Bukkit plugin metadata, SLF4J SPI registration
4. Architecture & Concurrency Rules

Respect strict thread boundaries when modifying listeners, services, or hooks:

Bukkit Main Thread:
MineBridgePlugin.onEnable / onDisable, MineBridgeCommand, PlayerEventListener, DeathListener, AdvancementListener, and InboundMessageProcessor scheduled broadcast drains (runTask).
Rule: Never touch Bukkit world/player collections or non-thread-safe plugin hooks off the main thread without verified thread safety.
Bukkit / Paper Async Chat Threads:
ChatListener / PaperChatBridge -> ChatMetadataService.
Rule: Guard against vanished/ignored/cancelled states carefully and ensure metadata/hook lookups (Vault, LuckPerms, Essentials, PlaceholderAPI) do not violate main-thread assumptions of external plugins.
JDA Gateway & REST Threads:
DiscordMessageListener, DiscordGatewayListener.
Rule: Never block JDA gateway callbacks. Enqueue inbound Discord messages onto InboundMessageProcessor (bounded capacity=100, batch=10, per-user 3/5s, global 10/1s).
Outgoing Bot Poll & Webhook Worker:
Bot mode drains via runTaskTimerAsynchronously (20L, 5L) into JDA using BlockingMessageQueue(100), OutboundSendGate, and ActiveClientSnapshot.
Webhook mode runs a single scheduled worker (MineBridge-WebhookWorker every 250ms in WebhookService).
Lifecycle Ordering Rule: When shutting down, flush/drain queued serverStop / outbound messages before setting terminal stop guards or calling shutdownNow() on executors (MB-001, MB-008). Never inject WebhookService without wiring its logger (MB-002).
Deduplication & Caching Primitives:
SlidingWindowDeduplicator: ChatDeduplicator (2s/4096), DiscordEventDeduplicator & AdvancementAnnouncementDeduplicator (10s/4096).
SkinAvatarService: TTL=60m, max=2000, Crafatar https://crafatar.com/avatars/{uuid}?overlay. Always normalize UUID handling and fall back gracefully to the configured default webhook avatar on missing UUID or lookup failure.
5. Modular Configuration & Backward-Compatibility Rules

MineBridge uses a 4-file modular config layout (config.yml, messages.yml, events.yml, advanced.yml), plus legacy-config.yml for CURRENT_MIGRATION_VERSION = 1.

When adding, renaming, or modifying any configuration key:

End-to-End Wiring Check (avoid dead config — see MB-003..MB-006, MB-009):
Resource YAML (src/main/resources/*.yml)
ConfigDefaults.java & ConfigValidator.java
ConfigLoader.java, ConfigManager.java, ConfigSnapshot.java
Consumer class actually reading the ConfigSnapshot getter (never hardcode booleans or wrong fallback hex colors when mapping settings)
DefaultModularConfigIntegrityTest and ConfigMigrationManagerTest
Migration & User Preservation:
Never silently overwrite user files on update; migrate through ConfigMigrationManager.
Preserve custom user templates and placeholders ({prefix}, {player}, {server}, {message}, etc.) across all active delivery modes (BOT, WEBHOOK, HYBRID).
Only change mode semantics or introduce new config switches when explicitly required and wired end-to-end.
Command Permissions Sync (MB-010):
Keep plugin.yml command permissions synchronized with MineBridgeCommandPolicy subcommand permissions so non-admin subcommands remain reachable.
6. Security & Formatting Invariants
Secrets Hygiene:
Never log Discord bot tokens or webhook URLs verbatim in exceptions, startup status, reload errors, or debug diagnostics.
Mention Safety:
Disable unintended @everyone / @here / @role / @user pings in both JDA Bot messages and Webhook JSON payloads ("allowed_mentions": {"parse": []} — see MB-007).
Discord Formatting Conventions:
Preserve compact author-style embeds, event colors, and player avatars.
No timestamps or footers by default (do not call setTimestamp() or add default footer branding).
Resolve {prefix} and {player} to their configured values in webhook usernames without silently stripping valid placeholders or falling back to server identity when player identity exists.
PlaceholderAPI & External Input:
Treat Discord-originating text, player chat, and item/death strings as untrusted input; sanitize formatting codes and escape markdown/mentions consistently according to direction.
7. Coding & Testing Workflow for Contributors
Before Writing Code
Check audit-report.md for any known open defect in the module you are touching.
Inspect both unit tests and DefaultModularConfigIntegrityTest / concurrency tests in src/test/java/com/minebridge/.
Keep changes tightly scoped; do not perform unrelated cleanups or modify build/ / bin/ generated artifacts. (Note MB-026: untracking/cleaning tracked bin/main/*.yml is a dedicated cleanup task.)
Writing Tests
Test behavior and invariants (payload structure, placeholder resolution, thread safety, lifecycle ordering, fallback behavior), not private implementation details or mocked tautologies.
Whenever fixing a bug from MB-001–MB-036, add a targeted regression test first or alongside the fix.
PR & Release Checklist
 All main Java changes compiled without new warnings.
 ./gradlew clean shadowJar test executed after final edit with 0 failures and 0 skipped tests.
 Version consistency verified across build.gradle, plugin.yml, Java constants (UpdateChecker / banner), docs, and changelogs if bumping versions.
 Built JAR (build/libs/MineBridge-*.jar) inspected for expected resources, relocations, and clean dependency shading.
 git status contains zero unintended artifacts, scratch files, or IDE noise.