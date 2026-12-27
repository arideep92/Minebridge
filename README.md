# MineBridge — Connect your Minecraft server and Discord community

Keep your players and Discord community connected with **MineBridge**, a configurable bridge between Minecraft and Discord. Share in-game chat, player activity, and server announcements with your community. With a bot-based setup, players can also see messages from Discord in Minecraft chat.

MineBridge supports bot, webhook, and hybrid connection modes, letting you choose how messages travel between your server and Discord. Its YAML configuration files let you enable features and customize messages to suit your community..


## Features

### Two-way chat with bot mode

Using a Discord bot connection, MineBridge can relay messages between your Minecraft server and Discord:

- Send Minecraft chat to your configured Discord channel.
- Relay Discord chat to players in-game.
- Customize the format of relayed messages.
- Choose bot or hybrid mode when you need Discord-to-Minecraft chat.

**Note:** Webhook-only mode is intended for outbound delivery to Discord. Use bot or hybrid mode for inbound Discord chat.

### Three connection modes

Choose the integration mode that matches your server setup:

- **BOT** — Connect through a Discord bot gateway. This is the default mode and supports bot-based features, including two-way chat relay.
- **WEBHOOK** — Send messages from Minecraft to Discord using a webhook.
- **HYBRID** — Use webhooks for outbound delivery and a bot connection for inbound chat and gateway features.

Configure the relevant bot token, Discord channel ID, or webhook URL for your chosen mode.

### Player and server announcements

MineBridge can send configurable Discord announcements for:

- Player joins and departures
- First-time player joins
- Player deaths
- Advancement and challenge completions
- Server startup and shutdown

You can enable or disable supported event types and customize their messages in the configuration files.

### In-game server information

MineBridge includes commands for managing the integration and checking server information. The plugin metadata lists these command options:

- `/minebridge help`
- `/minebridge status`
- `/minebridge server`
- `/minebridge players`
- `/minebridge reload` (requires `minebridge.admin`, default: `op`)
- `/mb ext [list|<id>|info <id>|enable <id>|disable <id> [--cascade]|reload <id>|diagnose <id>]` (short alias for `/minebridge extensions`, requires `minebridge.admin`, default: `op`)

`disable` accepts an optional `--cascade` flag to disable active dependent extensions in reverse dependency order. Command availability and permissions may depend on your configuration and the specific release.

### Discord bot presence

Configure the Discord bot’s status and activity text. Supported settings include activity types and placeholders for information such as the server name and current player count.

### Extension API — v1.3.0 (Core v1.7.0)

MineBridge v1.7.0 bundles `MineBridge-API 1.3.0` (backward-compatible with `1.0.0`, `1.1.0`, and `1.2.0` extensions). Compatible extensions can register Discord features such as:

- Slash commands
- Autocomplete handlers
- Buttons
- Select menus
- Modals

These are integration capabilities for extension developers; they are not necessarily ready-made commands or components included for server owners by default. Refer to the repository’s architecture documentation for API and extension details.

## Configuration

MineBridge organizes its settings across YAML configuration files, including settings for the Discord connection, messages, events, and advanced options. Use the configuration to select a connection mode, set the required credentials or webhook URL, enable supported features, and adjust message formats.

## Getting started

1. Download the MineBridge JAR from Modrinth or GitHub Releases.
2. Place the JAR file in your Minecraft server’s `plugins` folder.
3. Start the server once to generate MineBridge’s configuration files.
4. Configure your preferred connection mode and the required Discord bot, channel, or webhook details.
5. Check the setup documentation for any Discord permissions or gateway intents required by your chosen features.
6. Restart or reload the plugin as directed, then test the connection.

Keep your Discord bot token private. Grant the bot only the permissions needed for the features you plan to use.

## Compatibility

- **MineBridge Core `1.7.0`** implements **`MineBridge-API 1.3.0`** (backward-compatible with `1.0.0`, `1.1.0`, and `1.2.0` extensions).
- **Extension lifecycle & dependencies (`1.7.0`)**: Supports deferred post-enable extension activation, public `ExtensionLifecycleService` (`MineBridgeAPI#getExtensionLifecycleService()`), semantic extension versioning, required/optional dependency constraints, deterministic dependency-ordered initialization and shutdown, diagnostic snapshots, transactional reloads with failure reporting across `BOT`, `WEBHOOK`, and `HYBRID` modes, async interaction draining, and `/mb ext` (alias for `/minebridge extensions`) administrative commands.
- **Extension services (`1.6.0+`)**: Provides `DiscordRoleService` (`ROLE_MANAGEMENT`), `DiscordGuildEventRegistrar` (`GUILD_MODERATION` with `GatewayIntent.GUILD_MODERATION`), and `DiscordDirectMessageService` (`DIRECT_MESSAGES`) over Core's single JDA client.
- **MineBridge-LinkedPlayer `1.1.0`**: Targets `MineBridge-API 1.3.0` and requires `MineBridge Core >= 1.7.0`. Install/upgrade `MineBridge-1.7.0.jar` before `MineBridge-LinkedPlayer-1.1.0-all.jar`.

### Upgrading & Rollback

- **Upgrade**: Stop the Paper server, back up `plugins/MineBridge/` and the previous `MineBridge-*.jar`, replace it with `MineBridge-1.7.0.jar`, and start the server. Check `/mb ext` after startup.
- **Rollback**: Stop the server, replace `MineBridge-1.7.0.jar` with the backed-up previous JAR (e.g., `MineBridge-1.6.0.jar`), and restore configuration backups if needed. Note that extensions compiled against `MineBridge-API 1.2.0` dependency APIs require Core `1.6.0+`.

Check the latest release and setup documentation for current Minecraft server and Java requirements before installing. Verify compatibility for the specific MineBridge release you intend to use.

## Links

- [Download MineBridge on Modrinth](https://modrinth.com/plugin/minebridge)
- [Source code, releases, and documentation on GitHub](https://github.com/arideep92/Minebridge)

MineBridge is licensed under the **Apache License 2.0**.
