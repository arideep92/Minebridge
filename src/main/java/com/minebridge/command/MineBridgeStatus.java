package com.minebridge.command;

import com.minebridge.discord.IntegrationMode;

import java.util.ArrayList;
import java.util.List;

public record MineBridgeStatus(
        IntegrationMode mode,
        String discordState,
        boolean channelAvailable,
        int outgoingQueueSize,
        int outgoingQueueCapacity,
        long uptimeMillis,
        boolean chatRelayEnabled,
        boolean joinLeaveNotificationsEnabled,
        long outgoingDropped,
<<<<<<< HEAD
        boolean luckPermsAvailable) {
=======
        boolean luckPermsAvailable,
        String webhookState,
        boolean webhookDestinationValid) {

    public MineBridgeStatus(
            IntegrationMode mode,
            String discordState,
            boolean channelAvailable,
            int outgoingQueueSize,
            int outgoingQueueCapacity,
            long uptimeMillis,
            boolean chatRelayEnabled,
            boolean joinLeaveNotificationsEnabled,
            long outgoingDropped,
            boolean luckPermsAvailable) {
        this(
                mode,
                discordState,
                channelAvailable,
                outgoingQueueSize,
                outgoingQueueCapacity,
                uptimeMillis,
                chatRelayEnabled,
                joinLeaveNotificationsEnabled,
                outgoingDropped,
                luckPermsAvailable,
                mode == IntegrationMode.WEBHOOK ? discordState : "NOT_CONFIGURED",
                mode == IntegrationMode.WEBHOOK && channelAvailable);
    }
>>>>>>> origin/main

    public MineBridgeStatus(
            String discordState,
            boolean channelAvailable,
            int outgoingQueueSize,
            int outgoingQueueCapacity,
            long uptimeMillis,
            boolean chatRelayEnabled,
            boolean joinLeaveNotificationsEnabled) {
        this(
                IntegrationMode.BOT,
                discordState,
                channelAvailable,
                outgoingQueueSize,
                outgoingQueueCapacity,
                uptimeMillis,
                chatRelayEnabled,
                joinLeaveNotificationsEnabled,
                0L,
                false);
    }

    public MineBridgeStatus(
            String discordState,
            boolean channelAvailable,
            int outgoingQueueSize,
            int outgoingQueueCapacity,
            long uptimeMillis,
            boolean chatRelayEnabled,
            boolean joinLeaveNotificationsEnabled,
            long outgoingDropped) {
        this(
                IntegrationMode.BOT,
                discordState,
                channelAvailable,
                outgoingQueueSize,
                outgoingQueueCapacity,
                uptimeMillis,
                chatRelayEnabled,
                joinLeaveNotificationsEnabled,
                outgoingDropped,
                false);
    }

    public List<String> formatLines() {
        List<String> lines = new ArrayList<>();
        lines.add("§bMineBridge §7Status:");
        lines.add("§7Mode: §f" + (mode != null ? mode.name() : "BOT"));
        if (mode == IntegrationMode.WEBHOOK) {
            lines.add("§7Webhook status: " + colorForWebhook(discordState) + discordState);
            lines.add("§7Webhook destination: "
                    + (channelAvailable ? "§aValid" : "§cInvalid / Unconfigured"));
<<<<<<< HEAD
=======
        } else if (mode == IntegrationMode.HYBRID) {
            lines.add("§7Discord bot: " + colorForConnection(discordState) + discordState);
            lines.add("§7Configured channel: "
                    + (channelAvailable ? "§aAvailable" : "§cUnavailable"));
            lines.add("§7Webhook status: " + colorForWebhook(webhookState) + webhookState);
            lines.add("§7Webhook destination: "
                    + (webhookDestinationValid ? "§aValid" : "§cInvalid / Unconfigured"));
>>>>>>> origin/main
        } else {
            lines.add("§7Discord: " + colorForConnection(discordState) + discordState);
            lines.add("§7Configured channel: "
                    + (channelAvailable ? "§aAvailable" : "§cUnavailable"));
        }
        lines.add("§7Outgoing queue: §f" + outgoingQueueSize
                + "/" + outgoingQueueCapacity);
        lines.add("§7Outgoing dropped: §f" + outgoingDropped);
        lines.add("§7LuckPerms: " + (luckPermsAvailable ? "§aAvailable" : "§cUnavailable"));
        lines.add("§7Plugin uptime: §f" + formatUptime(uptimeMillis));
        lines.add("§7Chat relay: "
                + (chatRelayEnabled ? "§aEnabled" : "§cDisabled"));
        lines.add("§7Join/leave notifications: "
                + (joinLeaveNotificationsEnabled ? "§aEnabled" : "§cDisabled"));
        return List.copyOf(lines);
    }

    private static String colorForConnection(String state) {
        return "CONNECTED".equals(state) ? "§a" : "§c";
    }

    private static String colorForWebhook(String state) {
        return "READY".equals(state) ? "§a" : "§c";
    }

    private static String formatUptime(long uptimeMillis) {
        long totalSeconds = Math.max(0, uptimeMillis) / 1000;
        long days = totalSeconds / 86_400;
        long hours = (totalSeconds % 86_400) / 3_600;
        long minutes = (totalSeconds % 3_600) / 60;
        long seconds = totalSeconds % 60;

        if (days > 0) {
            return days + "d " + hours + "h " + minutes + "m";
        }
        if (hours > 0) {
            return hours + "h " + minutes + "m " + seconds + "s";
        }
        if (minutes > 0) {
            return minutes + "m " + seconds + "s";
        }
        return seconds + "s";
    }
}
