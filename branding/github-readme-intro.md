# MineBridge (Core) — README Introduction & Positioning

## Proposed README Introduction

```markdown
# MineBridge

**MineBridge** is a Minecraft-to-Discord bridge and extension runtime for Paper, Spigot, and Purpur servers.

It connects your in-game chat and server events to Discord using **Bot**, **Webhook**, or **Hybrid** integration modes, while acting as the central platform for MineBridge extensions. Instead of each addon opening its own Discord connection, `MineBridge` hosts a single shared Discord gateway and provides extensions with transactional slash-command sync, interactive component routing, role/DM/guild-event services, and dependency-aware lifecycle management.

## Who Should Use This

- **Server owners**: Install `MineBridge` on your server for configurable chat relay and event announcements, and optionally add extensions such as **MineBridge-LinkedPlayer** for account linking.
- **Extension developers**: Compile your plugin against **MineBridge-API** (`1.2.0`) to build Discord integrations on top of `MineBridge` without bundling JDA.

## Ecosystem Overview

- **MineBridge (Core `1.6.0`)**: The main server plugin (`plugins/MineBridge-*.jar`). Connects Minecraft and Discord, bundles `MineBridge-API 1.2.0`, and manages extensions.
- **MineBridge-API (`1.2.0`)**: The public Java contract compiled against by extension developers.
- **MineBridge-LinkedPlayer (`1.0.0`)**: An independent extension for secure Minecraft-to-Discord account linking.
```

## Positioning & Structure Recommendations

1. **Fix minor typo in current `README.md`**: Paragraph 2 currently ends with a double period (`community..`).
2. **Lead with the dual role (Bridge + Platform)**: State upfront that Core is both the Minecraft↔Discord bridge for server owners and the shared runtime for MineBridge extensions.
3. **Clarify compatibility explicitly**: State **Java 21** and **Spigot / Paper `1.20.6+`** (`api-version: '1.20'`) right in the Compatibility section instead of deferring to external setup docs.
4. **Separate Core features from Extension API capabilities**: Make it explicit that slash commands, buttons, select menus, modals, role sync, and guild-ban events are extension capabilities exposed by Core—not standalone end-user commands included in Core without an extension.
5. **Cross-link `MineBridge-API` and `MineBridge-LinkedPlayer` in the Links section**: Give users and developers direct navigation across the ecosystem.
