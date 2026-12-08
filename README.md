# 🌉 Minebridge: The Next-Generation Minecraft ⇄ Discord Synchronizer

[![Release](https://img.shields.io/github/v/release/arideep92/Minebridge?style=for-the-badge&color=5865F2&logo=github)](https://github.com/arideep92/Minebridge/releases)
[![Modrinth Downloads](https://img.shields.io/modrinth/dt/minebridge?style=for-the-badge&color=00AF5C&logo=modrinth)](https://modrinth.com/plugin/minebridge)
[![Tested Minecraft Versions](https://img.shields.io/badge/Minecraft-1.19%20%E2%86%92%201.21.x-informational?style=for-the-badge&logo=minecraft)](https://papermc.io)
[![Java Version](https://img.shields.io/badge/Java-17%20%7C%2021%2B-ED8B00?style=for-the-badge&logo=openjdk)](https://www.oracle.com/java/)
[![License](https://img.shields.io/github/license/arideep92/Minebridge?style=for-the-badge&color=red)](https://github.com/arideep92/Minebridge/blob/main/LICENSE)

---

## 📑 Table of Contents
1. [Overview](#-overview)
2. [Why Choose Minebridge?](#-why-choose-minebridge-vs-the-alternatives)
3. [Deep-Dive Feature Matrix](#-deep-dive-feature-matrix)
4. [Architecture & Performance](#-architecture--performance)
5. [Prerequisites](#-prerequisites)
6. [Step-by-Step Installation & Bot Setup](#-step-by-step-installation--bot-setup)
7. [Full Configuration File (`config.yml`)](#-full-configuration-breakdown)
8. [Placeholders Engine](#-placeholders-engine)
9. [Commands & Permissions](#-commands--permissions)
10. [Troubleshooting & Diagnostics](#-troubleshooting--diagnostics)
11. [Roadmap & Issue Reporting](#-roadmap--contributing)

---

## 📖 Overview

**Minebridge** is a modern, high-performance, asynchronous bridge designed to erase the gap between your Minecraft server and your Discord community. Built specifically to counter the bloat, sluggishness, and complexity of legacy bridge solutions, Minebridge gives server administrators absolute control over their community communications.

With Minebridge, in-game actions trigger immediate, rich, fully styled interactions inside your Discord channels, while Discord users can talk back directly to players in-game with zero latency. Powered by an asynchronous event bus, Minebridge handles hundreds of players and high-volume Discord channels without dropping a single tick from your server's TPS.

---

## ⚡ Why Choose Minebridge vs. The Alternatives?

| Feature | Legacy Bridge Plugins | Minebridge |
| :--- | :---: | :---: |
| **Main Thread Impact** | Often calls sync events on chat | **100% Non-Blocking & Asynchronous** |
| **Configuration Complexity** | 1,000+ lines across 6 config files | **Clean, unified, well-commented YAML** |
| **Chat Component Support** | Often limited to legacy `&` codes | **Full Kyori Adventure & MiniMessage Support** |
| **Webhook Emulation** | Complex setup, high failure rate | **Native Dynamic Webhooks with 3D Head Avatars** |
| **Security Handling** | Basic `@everyone` blocks | **Multi-tier regex filters & role-ping protection** |
| **Startup Footprint** | Heavy libraries, high RAM usage | **Lightweight engine, minimal memory overhead** |

---

## 🚀 Deep-Dive Feature Matrix

### 1. Two-Way Asynchronous Chat Relay
* **Game-to-Discord Relay:** Instant forwarding of all public Minecraft chat messages to a designated Discord channel.
* **Discord-to-Game Relay:** Messages posted in Discord appear instantly in the in-game chat bar with configurable prefixes, role styling, and hover/click events.
* **Webhook Avatar Emulation:** Instead of sending all chat through one static bot identity, Minebridge utilizes Discord Webhooks. Every message sent to Discord displays the player’s actual in-game skin avatar (via Crafatar/Minotar/Visage) and their exact in-game display name.

### 2. In-Game Life-Cycle & Event Logging
* **Dynamic Join & Leave Broadcasts:** Display customizable notifications when players connect or disconnect, complete with total online player counts.
* **Death Broadcasts with Context:** Relays detailed death messages directly from Minecraft’s damage engine (e.g., *“Player was blown up by a Creeper while fighting a Skeleton”*).
* **Advancement & Achievement Tracking:** Show off your players’ milestones! Sends rich Discord embeds whenever a player completes a challenge, goal, or advancement.
* **Server Status Alerts:** Automatically notifies your Discord server when the Minecraft server is starting, fully online, restarting, or shutting down.

### 3. Anti-Abuse, Moderation & Security Systems
* **Ping Suppression:** Automatically strips `@everyone`, `@here`, and unauthorized raw role tags from Minecraft chat before they hit Discord, preventing mass-ping raids.
* **Discord Markdown Sanitization:** Strips or translates spoilers (`||`), strikethroughs, and bold markers to keep in-game chat clean and readable.
* **Attachment & Image Detection:** When a Discord user uploads an image, video, or file, Minebridge renders a clickable, styled link in-game so players can view it in their browser.
* **Multi-Channel Routing:** Send public chat to your community channel, while routing administrative warnings, player reports, or console output to private staff channels.

---

## 🏗️ Architecture & Performance

Minebridge is engineered for high-concurrency environments.

```
       [ Minecraft Client ]
               │
      (In-Game Chat / Events)
               ▼
┌──────────────────────────────┐
│      Minebridge Engine       │
│  - Async Event Bus           │  ◄── Non-blocking (0 TPS drop)
│  - Sanitizer & Formatter     │
└──────────────┬───────────────┘
               │ (HTTP / WebSockets via JDA)
               ▼
       [ Discord API ]
               │
        [ Discord Guild ]
```

* **Non-Blocking Architecture:** Chat traffic, webhook dispatching, and avatar rendering run entirely off the server's main tick thread. Heavy chat traffic during events will never cause TPS drops or lag spikes.
* **Connection Keep-Alive:** Implements an intelligent reconnect protocol. If your server loses internet connectivity or Discord's Gateway experiences a blip, Minebridge safely queues critical events and reconnects without requiring a server reboot.

---

## 📋 Prerequisites

Before installing Minebridge, verify your server meets the following requirements:

* **Java Version:** Java 17 or Java 21+ (Match your Minecraft server runtime).
* **Server Software:** Paper, Purpur, Pufferfish, Spigot, or any high-performance Bukkit derivative.
  * *Supported Versions:* `1.19.x`, `1.20.x`, `1.21.x`.
* **A Discord Account** with permissions to create bots and manage servers.

---

## 🛠️ Step-by-Step Installation & Bot Setup

### Step 1: Create Your Discord Bot
1. Navigate to the **[Discord Developer Portal](https://discord.com/developers/applications)**.
2. Click **"New Application"** in the top-right corner. Give it a name (e.g., `MyServer Bridge`) and agree to the Terms of Service.
3. On the left sidebar, click **"Bot"**.
4. Scroll down to **"Privileged Gateway Intents"**. This is the **most critical step**:
   * ✅ Check **PRESENCE INTENT**
   * ✅ Check **SERVER MEMBERS INTENT**
   * ✅ Check **MESSAGE CONTENT INTENT** *(Required to read messages from Discord)*.
5. Click **"Reset Token"**, authenticate, and copy your **Bot Token**. *Keep this secret!*

### Step 2: Invite the Bot to Your Guild
1. On the left menu, select **OAuth2** ➔ **URL Generator**.
2. Under **Scopes**, select:
   * ✅ `bot`
   * ✅ `applications.commands`
3. Under **Bot Permissions**, select:
   * ✅ `View Channels`
   * ✅ `Send Messages`
   * ✅ `Manage Messages` (optional, for cleanup)
   * ✅ `Embed Links`
   * ✅ `Attach Files`
   * ✅ `Read Message History`
   * ✅ `Manage Webhooks` *(Required for dynamic player skins)*.
4. Copy the generated URL at the bottom, paste it into your browser, select your Discord server, and click **Authorize**.

### Step 3: Install the Plugin
1. Download the latest `Minebridge-x.x.x.jar` from [Modrinth](https://modrinth.com/plugin/minebridge) or [GitHub Releases](https://github.com/arideep92/Minebridge/releases).
2. Place the `.jar` into your server’s `plugins/` directory.
3. Start your server once to generate the configuration files:
   ```bash
   java -Xms4G -Xmx4G -jar paper.jar nogui
   ```
4. Stop the server, or proceed to edit `plugins/Minebridge/config.yml`.

---

## ⚙️ Full Configuration Breakdown

Below is a detailed overview of the configuration (`config.yml`). 

```yaml
# ==============================================================================
#                             MINEBRIDGE CONFIGURATION
# ==============================================================================
# Ensure you have properly enabled 'Message Content Intent' in the Discord Dev Portal.

bot:
  # Paste your bot token below
  token: "YOUR_DISCORD_BOT_TOKEN_HERE"
  
  # Status displayed under the bot's Discord profile
  activity:
    enabled: true
    type: "WATCHING" # Options: PLAYING, STREAMING, LISTENING, WATCHING, COMPETING
    text: "over {online_players}/{max_players} players"
    update_interval_seconds: 60

channels:
  # The Discord text channel ID where in-game chat is sent and received
  main_chat: "123456789012345678"
  
  # Channel for administrative logs (Leaves, Joins, Deaths)
  # Leave empty ("") if you want everything to go to the main_chat channel
  events_channel: ""
  
  # Dedicated channel for console output (Leave blank to disable)
  console_channel: ""

webhooks:
  # Enable dynamic webhooks to display players' custom skins and names
  use_webhooks: true
  # Skin API provider. Options: crafatar, minotar, visage
  avatar_provider: "crafatar"
  # Fallback avatar URL for system announcements or offline players
  fallback_avatar: "https://crafatar.com/avatars/steve"

formats:
  # Format of messages sent FROM Discord TO Minecraft
  discord_to_minecraft:
    chat: "&9[Discord] &b{role_color}{user}&f: {message}"
    reply: "&9[Discord] &b{user} &7(replying to &f{replied_user}&7)&f: {message}"
    attachment: "&9[Discord] &b{user}&f uploaded a file: &e&n{url}&r"
    
  # Format of messages sent FROM Minecraft TO Discord (Used when webhooks are disabled)
  minecraft_to_discord:
    chat: "**{player}**: {message}"

events:
  server:
    startup_message: "✅ **The server has successfully started!**"
    shutdown_message: "🛑 **The server has stopped.**"
  
  player:
    join:
      enabled: true
      message: "📥 **{player}** joined the server. (`{online_players}/{max_players}`)"
    
    quit:
      enabled: true
      message: "📤 **{player}** left the server. (`{online_players}/{max_players}`)"
      
    death:
      enabled: true
      message: "💀 {death_message}"
      
    advancement:
      enabled: true
      message: "🏆 **{player}** has achieved **[{advancement_name}]**!"
      description: "{advancement_description}"

filters:
  # Strip dangerous mentions from game chat
  filter_everyone_and_here: true
  # Block custom role mentions (<@&ID>)
  filter_role_mentions: true
  # List of words to censor (Exact match or substring)
  banned_words:
    - "badword1"
    - "badword2"

performance:
  # Run all Webhook HTTP operations on worker threads
  async_http: true
  # Maximum network timeout in milliseconds
  timeout_ms: 5000
```

---

## 🧩 Placeholders Engine

Minebridge includes a built-in replacement engine that can be configured in any message or embed:

### Player & Server Variables
| Placeholder | Replaced Output | Context Used |
| :--- | :--- | :--- |
| `{player}` | The real name of the player | In-game events |
| `{display_name}` | Player's formatted or nick-name | In-game events |
| `{online_players}` | Current number of connected players | Global |
| `{max_players}` | Total server capacity slots | Global |
| `{server_tps}` | Formatted current TPS (e.g. `20.0`) | Server alerts / Bot status |
| `{server_uptime}` | Running time since last boot | Server alerts |

### Discord Variables
| Placeholder | Replaced Output | Context Used |
| :--- | :--- | :--- |
| `{user}` | The Discord username or server nickname | Discord to MC |
| `{role}` | The sender's highest Discord role | Discord to MC |
| `{role_color}` | Minecraft color code matching top role | Discord to MC |
| `{message}` | The message body content | Chat Relays |
| `{channel}` | Name of the channel message was sent in | Chat Relays |

---

## 💻 Commands & Permissions

Minebridge comes with administrative controls so you can manage your connection on the fly without rebooting your Minecraft server.

```
/minebridge reload   - Reloads all YAML configurations and reconnects the bot
/minebridge status   - Displays gateway latency, online status, and channel IDs
/minebridge send     - Force-sends a raw test message to the configured Discord channel
```

### Permissions Breakdown
| Command / Node | Default | Description |
| :--- | :---: | :--- |
| `minebridge.admin` | `OP` | Grants access to `/minebridge reload` and status checks |
| `minebridge.chat` | `true` | Allows the player's chat messages to be sent to Discord |
| `minebridge.bypass.filter` | `OP` | Bypasses in-game chat filtering and mention suppression |
| `minebridge.see.attachments` | `true` | Grants permission to see Discord attachment links in-game |

---

## ❓ Troubleshooting & Diagnostics

### 1. Bot connects, but no messages arrive from Discord to Minecraft
* **Cause:** Missing Privileged Gateway Intents.
* **Fix:** Go back to the [Discord Developer Portal](https://discord.com/developers/applications), select your bot, open the **Bot** tab, and toggle **MESSAGE CONTENT INTENT** to the **ON** position. Save changes, then run `/minebridge reload`.

### 2. Error: `Cannot execute webhook: 403 Forbidden`
* **Cause:** The bot does not have permissions to create or manage webhooks in that text channel.
* **Fix:** Go to your Discord Channel Settings ➔ **Permissions** ➔ Select your Bot's Role ➔ Enable **Manage Webhooks**.

### 3. Error: `Invalid Token` upon server boot
* **Cause:** The token provided in `config.yml` is incorrect or contains quotes/whitespace errors.
* **Fix:** Reset the token in the Developer Portal, copy it, and paste it carefully inside quotes: `token: "YOUR_TOKEN_HERE"`.

### 4. Avatars are displaying as the default Steve skin
* **Cause:** The server is running in offline mode (`online-mode=false`), or your skin cache API is experiencing downtime.
* **Fix:** Ensure the server is connected to Mojang authentication servers, or change `avatar_provider` in `config.yml` to another supported provider.

---

## 🗺️ Roadmap & Contributing

Minebridge is actively maintained and continuously improved. Upcoming planned milestones:
- [ ] Direct Discord-to-Minecraft Console Command Execution with role-based permission tiers.
- [ ] Integration with LuckPerms for synced chat prefixes.
- [ ] Voice channel proximity alerts.
- [ ] Multi-server BungeeCord / Velocity network sync.

### Reporting Issues
Have a bug to report or a feature you'd like to see?
* **Issue Tracker:** [GitHub Issues](https://github.com/arideep92/Minebridge/issues)
* **Pull Requests:** Open a PR on the [GitHub Repository](https://github.com/arideep92/Minebridge).

---

## 📄 License
Minebridge is licensed under the terms of the open-source **APACHE 2.0**. You are free to modify, fork, distribute, and integrate this software into your servers without restriction.
