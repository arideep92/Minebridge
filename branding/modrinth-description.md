# MineBridge (Core) — Modrinth Project Description

> **Verified Modrinth Listing:** https://modrinth.com/plugin/minebridge

---

**MineBridge** connects your Minecraft server with your Discord community and serves as the central runtime platform for MineBridge extensions.

## What it does

MineBridge relays chat and server events between Minecraft and Discord using **Bot**, **Webhook**, or **Hybrid** mode. When you also run MineBridge extensions (such as account-linking or moderation addons), MineBridge Core manages their lifecycle, dependencies, and Discord interactions over a single shared bot connection.

## Key features

- **Flexible connection modes**:
  - **Bot mode**: Two-way chat relay between Minecraft and Discord, plus gateway-backed extension support.
  - **Webhook mode**: Outbound-only delivery from Minecraft to Discord via webhook.
  - **Hybrid mode**: Outbound webhook delivery combined with a bot gateway for inbound Discord chat and extensions.
- **Configurable event announcements**: Relay player joins, departures, first-time joins, deaths, advancements/challenges, and server startup/shutdown messages.
- **Bot presence & formatting**: Configure Discord bot activity status, placeholders, and message formatting across modular YAML files (`config.yml`, `messages.yml`, `events.yml`, `advanced.yml`).
- **In-game management**:
  - `/minebridge help`, `/minebridge status`, `/minebridge server`, `/minebridge players`
  - `/minebridge reload` (`minebridge.admin`, default: `op`)
  - `/minebridge extensions <list|info|enable|disable|reload|diagnose>` (`minebridge.admin`, default: `op`; supports `--cascade` on `disable`)
- **Extension platform (`MineBridge-API 1.2.0`)**: Hosts a single shared JDA client for extensions with dependency resolution, transactional reloads, async interaction draining, and Discord role, DM, and guild-moderation event services.

## How it fits into the MineBridge ecosystem

- **MineBridge (Core `1.6.0`)**: The main Paper/Spigot plugin you install in `plugins/`. Required for all MineBridge extensions.
- **MineBridge-API (`1.2.0`)**: Public Java API for extension developers (already bundled inside Core at runtime—do not install separately).
- **MineBridge-LinkedPlayer (`1.0.0`)**: Optional extension for Minecraft-to-Discord account linking.

## Requirements and compatibility

- **Server software**: Paper, Spigot, or Purpur (`api-version: '1.20'`, built against `1.20.6-R0.1-SNAPSHOT`)
- **Java**: Java 21 or newer
- **Optional plugin hooks**: LuckPerms, Vault, Essentials, Multiverse-Core, PlaceholderAPI
- **Extension compatibility**: Bundles `MineBridge-API 1.2.0` (backward-compatible with `1.0.0` and `1.1.0` extensions)

## Installation

1. Download `MineBridge-1.6.0.jar` from Modrinth or GitHub Releases and place it in `plugins/`.
2. Start the server once to generate the configuration files under `plugins/MineBridge/`.
3. Configure your integration mode (`BOT`, `WEBHOOK`, or `HYBRID`) and Discord bot token, channel ID, or webhook URL.
4. Restart or run `/minebridge reload`, then check `/minebridge status`.

Keep your Discord bot token private and grant only the Discord permissions needed for the features you enable.

## Documentation and support

- **GitHub (source, releases, and documentation)**: https://github.com/arideep92/Minebridge
- **License**: Apache License 2.0

## Suggested Modrinth Metadata

- **Primary Category**: `Social` (or `Utility`)
- **Additional Categories**: `Management`, `Chat`
- **Loaders**: `Paper`, `Spigot`, `Purpur`
