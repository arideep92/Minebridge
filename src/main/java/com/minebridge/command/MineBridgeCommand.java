package com.minebridge.command;

import com.minebridge.MineBridgePlugin;
import com.minebridge.config.ConfigManager;
import com.minebridge.discord.DiscordService;
import com.minebridge.discord.ReloadResult;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

public final class MineBridgeCommand implements CommandExecutor, TabCompleter {

    private final MineBridgePlugin plugin;
    private final DiscordService discord;
    private final ConfigManager config;

    public MineBridgeCommand(MineBridgePlugin plugin, DiscordService discord) {
        this.plugin = plugin;
        this.discord = discord;
        this.config = plugin != null ? plugin.getConfigManager() : null;
    }

    public MineBridgeCommand(MineBridgePlugin plugin) {
        this(plugin, plugin != null ? plugin.getDiscordService() : null);
    }

    @Override
    public boolean onCommand(
            CommandSender sender, Command command, String label, String[] args) {

        String subcommand = args.length == 0
                ? "help" : args[0].toLowerCase(Locale.ROOT);
        boolean canAdminister = sender.hasPermission("minebridge.admin");
        ConfigManager.Settings settings = config != null ? config.currentSettings() : null;
        boolean serverStatusEnabled = settings != null && settings.serverStatusEnabled();
        boolean playerListEnabled = settings != null && settings.playerListEnabled();
        if (!MineBridgeCommandPolicy.canExecute(
                subcommand, canAdminister, serverStatusEnabled, playerListEnabled)) {
            if ("server".equals(subcommand) && !serverStatusEnabled) {
                sender.sendMessage("§cThe server status command is disabled in configuration.");
                return true;
            }
            if ("players".equals(subcommand) && !playerListEnabled) {
                sender.sendMessage("§cThe player list command is disabled in configuration.");
                return true;
            }
            sender.sendMessage("§cUnknown command. Use /minebridge help");
            return true;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
            if (args.length > 1) {
                sender.sendMessage("§cUsage: /minebridge <"
                        + String.join("|", MineBridgeCommandPolicy.visibleCommands(
                                canAdminister, serverStatusEnabled, playerListEnabled))
                        + ">");
                return true;
            }
            sender.sendMessage("§bMineBridge §7Commands:");
            sender.sendMessage("§f/minebridge status §7- Check Discord connection");
            if (serverStatusEnabled) {
                sender.sendMessage("§f/minebridge server §7- Show online count and capacity");
            }
            if (playerListEnabled) {
                sender.sendMessage("§f/minebridge players §7- Show online players");
            }
            if (canAdminister) {
                sender.sendMessage("§f/minebridge reload §7- Reload configuration");
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("status")) {
            if (args.length > 1) {
                sender.sendMessage("§cUsage: /minebridge status");
                return true;
            }
            MineBridgeStatus status = plugin != null
                    ? plugin.getStatus()
                    : (discord != null ? discord.getStatus(0) : null);
            if (status != null) {
                status.formatLines().forEach(sender::sendMessage);
            } else {
                sender.sendMessage("§cMineBridge status is currently unavailable.");
            }
            return true;
        }

        if (args[0].equalsIgnoreCase("server")) {
            if (args.length > 1) {
                sender.sendMessage("§cUsage: /minebridge server");
                return true;
            }
            if (plugin == null || plugin.getServer() == null) {
                sender.sendMessage("§cServer information is currently unavailable.");
                return true;
            }
            int online = plugin.getServer().getOnlinePlayers().size();
            int max = plugin.getServer().getMaxPlayers();
            String rawTemplate = settings.messages().getOrDefault(
                    "messages.server-status",
                    "&7Server &8| &a{online}&7/&f{max} players online");
            String template = config != null ? config.color(rawTemplate) : rawTemplate;
            sender.sendMessage(ServerInfoFormatter.formatServerStatus(
                    template, online, max));
            return true;
        }

        if (args[0].equalsIgnoreCase("players")) {
            if (args.length > 1) {
                sender.sendMessage("§cUsage: /minebridge players");
                return true;
            }
            if (plugin == null || plugin.getServer() == null) {
                sender.sendMessage("§cPlayer list information is currently unavailable.");
                return true;
            }
            List<String> names = plugin.getServer().getOnlinePlayers().stream()
                    .map(Player::getName)
                    .collect(Collectors.toList());
            int online = names.size();
            int max = plugin.getServer().getMaxPlayers();
            String rawTemplate = settings.messages().getOrDefault(
                    "messages.player-list",
                    "&7Online players (&f{online}&7/&f{max}&7): {players}");
            String template = config != null ? config.color(rawTemplate) : rawTemplate;
            sender.sendMessage(ServerInfoFormatter.formatPlayerList(
                    template, online, max, names));
            return true;
        }

        if (args[0].equalsIgnoreCase("reload")) {
            if (args.length > 1) {
                sender.sendMessage("§cUsage: /minebridge reload");
                return true;
            }
<<<<<<< HEAD
            sender.sendMessage("§eMineBridge reload requested; applying configuration...");
            plugin.reloadMineBridge((ReloadResult result) -> sender.sendMessage(
                    (result.successful() ? "§a" : "§c") + result.message()));
=======
            if (plugin == null) {
                sender.sendMessage("§cMineBridge reload is unavailable.");
                return true;
            }
            sender.sendMessage("§eMineBridge reload requested; applying configuration...");
            plugin.reloadMineBridge((ReloadResult result) -> {
                if (result != null) {
                    sender.sendMessage((result.successful() ? "§a" : "§c") + result.message());
                }
            });
>>>>>>> origin/main
            return true;
        }

        sender.sendMessage("§cUnknown command. Use /minebridge help");
        return true;
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            ConfigManager.Settings settings = config != null ? config.currentSettings() : null;
            boolean serverStatusEnabled = settings != null && settings.serverStatusEnabled();
            boolean playerListEnabled = settings != null && settings.playerListEnabled();
            return MineBridgeCommandPolicy.visibleCommands(
                            sender.hasPermission("minebridge.admin"),
                            serverStatusEnabled,
                            playerListEnabled).stream()
                    .filter(value -> value.startsWith(args[0].toLowerCase(Locale.ROOT)))
                    .toList();
        }
        return List.of();
    }
}
