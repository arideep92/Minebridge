package com.minebridge.command;

import com.minebridge.core.command.ExtensionLifecycleController;
import com.minebridge.core.command.resilience.ExtensionDiagnosticSnapshot;
import org.bukkit.command.CommandSender;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;

/**
 * Handles {@code /minebridge extensions ...} administrative subcommands and tab completion.
 */
public final class ExtensionAdminCommandHandler {

    private static final List<String> SUBCOMMANDS =
            List.of("list", "info", "enable", "disable", "reload", "diagnose");

    private final ExtensionLifecycleController controller;
    private final Executor mainThreadExecutor;

    public ExtensionAdminCommandHandler(
            ExtensionLifecycleController controller,
            Executor mainThreadExecutor) {
        this.controller = Objects.requireNonNull(controller, "controller must not be null");
        this.mainThreadExecutor = mainThreadExecutor != null ? mainThreadExecutor : Runnable::run;
    }

    public boolean handle(CommandSender sender, String[] args) {
        if (args.length < 2) {
            handleList(sender, new String[]{args[0], "list"});
            return true;
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        switch (action) {
            case "list" -> handleList(sender, args);
            case "info" -> handleInfo(sender, args);
            case "enable" -> handleEnable(sender, args);
            case "disable" -> handleDisable(sender, args);
            case "reload" -> handleReload(sender, args);
            case "diagnose" -> handleDiagnose(sender, args);
            default -> {
                // Support short form: /mb ext <id>
                if (args.length == 2 && controller.inspect(args[1]).isPresent()) {
                    handleInfo(sender, new String[]{args[0], "info", args[1]});
                } else if (args.length == 2) {
                    sender.sendMessage("§cUnknown extension '" + args[1] + "'. Use /mb ext list");
                } else {
                    sendUsage(sender);
                }
            }
        }
        return true;
    }

    public List<String> tabComplete(String[] args) {
        if (args.length == 2) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            java.util.ArrayList<String> suggestions = new java.util.ArrayList<>();
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(prefix)) {
                    suggestions.add(sub);
                }
            }
            for (ExtensionLifecycleController.ExtensionSummary entry : controller.list()) {
                if (entry.extensionId().toLowerCase(Locale.ROOT).startsWith(prefix)
                        && !suggestions.contains(entry.extensionId())) {
                    suggestions.add(entry.extensionId());
                }
            }
            return List.copyOf(suggestions);
        }
        if (args.length == 3) {
            String action = args[1].toLowerCase(Locale.ROOT);
            if ("info".equals(action)
                    || "enable".equals(action)
                    || "disable".equals(action)
                    || "reload".equals(action)
                    || "diagnose".equals(action)) {
                String prefix = args[2].toLowerCase(Locale.ROOT);
                return controller.list().stream()
                        .map(ExtensionLifecycleController.ExtensionSummary::extensionId)
                        .filter(id -> id.toLowerCase(Locale.ROOT).startsWith(prefix))
                        .toList();
            }
        }
        if (args.length == 4 && "disable".equalsIgnoreCase(args[1])) {
            String prefix = args[3].toLowerCase(Locale.ROOT);
            if ("--cascade".startsWith(prefix)) {
                return List.of("--cascade");
            }
        }
        return List.of();
    }

    private void handleList(CommandSender sender, String[] args) {
        if (args.length != 2) {
            sender.sendMessage("§cUsage: /minebridge extensions list");
            return;
        }
        List<ExtensionLifecycleController.ExtensionSummary> entries = controller.list();
        if (entries.isEmpty()) {
            sender.sendMessage("§7No MineBridge extensions are registered.");
            return;
        }
        sender.sendMessage("§bMineBridge Extensions (" + entries.size() + "):");
        for (ExtensionLifecycleController.ExtensionSummary entry : entries) {
            sender.sendMessage("§f- " + entry.extensionId()
                    + " §7v" + entry.version()
                    + " §8| §e" + entry.lifecycleState()
                    + " §8| health=§f" + entry.healthState()
                    + " §8| deps=" + (entry.dependenciesSatisfied() ? "§aOK" : "§cUNRESOLVED"));
        }
    }

    private void handleInfo(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage("§cUsage: /minebridge extensions info <id>");
            return;
        }
        Optional<ExtensionLifecycleController.ExtensionInspection> infoOpt = controller.inspect(args[2]);
        if (infoOpt.isEmpty()) {
            sender.sendMessage("§cUnknown extension '" + args[2] + "'.");
            return;
        }
        ExtensionLifecycleController.ExtensionInspection info = infoOpt.get();
        ExtensionDiagnosticSnapshot snap = info.snapshot();
        sender.sendMessage("§bExtension: §f" + info.name() + " §7(" + snap.extensionId() + " v" + snap.extensionVersion() + ")");
        sender.sendMessage("§7API: §f>=" + info.minimumApiVersion()
                + info.maximumApiVersion().map(max -> " <=" + max).orElse("")
                + " §8| §7State: §f" + snap.lifecycleState()
                + " §8| §7Health: §f" + snap.healthState());
        sender.sendMessage("§7Generation: §f" + snap.generation()
                + " §8| §7Commands: §f" + snap.commandCount()
                + " §8| §7Components: §f" + snap.componentCount());
        sender.sendMessage("§7Required deps: §f" + formatList(snap.requiredDependencies())
                + " §8| §7Optional deps: §f" + formatList(snap.optionalDependencies()));
        sender.sendMessage("§7Active dependents: §f" + formatList(info.activeDependents()));
        info.lastOperation().ifPresent(op -> sender.sendMessage("§7Last operation: §f" + op));
        info.failureReason().ifPresent(reason -> sender.sendMessage("§cFailure: §f" + reason));
    }

    private void handleEnable(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage("§cUsage: /minebridge extensions enable <id>");
            return;
        }
        ExtensionLifecycleController.LifecycleOperationResult res = controller.enable(args[2]);
        sender.sendMessage((res.isSuccess() ? "§a" : "§c") + res.message());
    }

    private void handleDisable(CommandSender sender, String[] args) {
        if (args.length < 3 || args.length > 4) {
            sender.sendMessage("§cUsage: /minebridge extensions disable <id> [--cascade]");
            return;
        }
        boolean cascade = false;
        if (args.length == 4) {
            if ("--cascade".equalsIgnoreCase(args[3])) {
                cascade = true;
            } else {
                sender.sendMessage("§cUsage: /minebridge extensions disable <id> [--cascade]");
                return;
            }
        }
        String extId = args[2];
        controller.disableAsync(extId, cascade, mainThreadExecutor)
                .whenComplete((res, error) -> mainThreadExecutor.execute(() -> {
                    if (error != null) {
                        sender.sendMessage("§cFailed to disable '" + extId + "': " + error.getMessage());
                        return;
                    }
                    if (res.status() == ExtensionLifecycleController.OperationStatus.DEPENDENCY_CONFLICT) {
                        sender.sendMessage("§cCannot disable '" + extId + "'.");
                        sender.sendMessage("§7Active dependent extensions:");
                        for (String dep : res.activeDependents()) {
                            sender.sendMessage("§f- " + dep);
                        }
                        sender.sendMessage("§7Use §f--cascade §7to disable dependent extensions first.");
                        return;
                    }
                    sender.sendMessage((res.isSuccess() ? "§a" : "§c") + res.message());
                }));
    }

    private void handleReload(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage("§cUsage: /minebridge extensions reload <id>");
            return;
        }
        ExtensionLifecycleController.LifecycleOperationResult res = controller.reload(args[2]);
        sender.sendMessage((res.isSuccess() ? "§a" : "§c") + res.message());
    }

    private void handleDiagnose(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage("§cUsage: /minebridge extensions diagnose <id>");
            return;
        }
        Optional<ExtensionLifecycleController.ExtensionDiagnosis> diagOpt = controller.diagnose(args[2]);
        if (diagOpt.isEmpty()) {
            sender.sendMessage("§cUnknown extension '" + args[2] + "'.");
            return;
        }
        ExtensionLifecycleController.ExtensionDiagnosis diag = diagOpt.get();
        ExtensionDiagnosticSnapshot snap = diag.snapshot();
        sender.sendMessage("§bDiagnostics for §f" + snap.extensionId() + " §7v" + snap.extensionVersion());
        sender.sendMessage("§7Lifecycle: §f" + snap.lifecycleState()
                + " §8| §7Health: §f" + snap.healthState()
                + " §8| §7Generation: §f" + snap.generation());
        sender.sendMessage("§7API Compatible: §f" + snap.apiCompatible()
                + " §8| §7Deps Resolved: §f" + snap.dependencyResolved());
        sender.sendMessage("§7Registrations: §fcommands=" + snap.commandCount()
                + ", components=" + snap.componentCount());
        sender.sendMessage("§7Failures: §fhandler=" + snap.handlerFailures()
                + ", timeout=" + snap.handlerTimeouts()
                + ", delivery=" + snap.deliveryFailures()
                + ", lifecycle=" + snap.lifecycleFailures()
                + ", stragglers=" + snap.shutdownStragglers());
        sender.sendMessage("§7Dependencies: §freq=" + formatList(snap.requiredDependencies())
                + ", opt=" + formatList(snap.optionalDependencies())
                + ", activeDependents=" + formatList(diag.activeDependents()));
        diag.lastOperation().ifPresent(op -> sender.sendMessage("§7Last operation: §f" + op));
        for (String warning : snap.warnings()) {
            sender.sendMessage("§eWarning: §f" + warning);
        }
        for (String error : snap.errors()) {
            sender.sendMessage("§cError: §f" + error);
        }
    }

    private static void sendUsage(CommandSender sender) {
        sender.sendMessage("§cUsage: /mb ext [list|<id>|info <id>|enable <id>|disable <id> [--cascade]|reload <id>|diagnose <id>]");
    }

    private static String formatList(List<String> items) {
        return items.isEmpty() ? "none" : String.join(", ", items);
    }
}
