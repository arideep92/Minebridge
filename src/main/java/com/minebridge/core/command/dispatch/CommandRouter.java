package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AutocompleteHandler;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandHandler;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.command.SubcommandGroupDefinition;
import com.minebridge.core.command.sync.ScopeKey;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Lock-free immutable-snapshot command router mapping {@code (ScopeKey, commandName, path)}
 * to extension-owned {@link SlashCommandHandler} and {@link AutocompleteHandler} instances.
 */
public final class CommandRouter {

    public record ResolvedSlashRoute(
            String extensionId,
            long generation,
            CommandScope commandScope,
            SlashCommandHandler handler) {
    }

    public record ResolvedAutocompleteRoute(
            String extensionId,
            long generation,
            CommandScope commandScope,
            AutocompleteHandler handler) {
    }

    public static final class RoutedCommand {
        private final String extensionId;
        private final long generation;
        private final CommandScope commandScope;
        private final SlashCommandHandler topLevelHandler;
        private final Map<String, SlashCommandHandler> subcommandHandlers;
        private final Map<String, AutocompleteHandler> autocompleteHandlers;

        private RoutedCommand(
                String extensionId,
                long generation,
                CommandScope commandScope,
                SlashCommandHandler topLevelHandler,
                Map<String, SlashCommandHandler> subcommandHandlers,
                Map<String, AutocompleteHandler> autocompleteHandlers) {
            this.extensionId = extensionId;
            this.generation = generation;
            this.commandScope = commandScope;
            this.topLevelHandler = topLevelHandler;
            this.subcommandHandlers = subcommandHandlers;
            this.autocompleteHandlers = autocompleteHandlers;
        }

        public static RoutedCommand from(
                String extensionId, long generation, SlashCommandDefinition def) {
            Map<String, SlashCommandHandler> subs = new HashMap<>();
            Map<String, AutocompleteHandler> ac = new HashMap<>();

            indexOptions("", "", def.getOptions(), ac);

            for (SubcommandDefinition sub : def.getSubcommands()) {
                String pathKey = subKey("", sub.getName());
                subs.put(pathKey, sub.getHandler());
                indexOptions("", sub.getName(), sub.getOptions(), ac);
            }
            for (SubcommandGroupDefinition group : def.getSubcommandGroups()) {
                for (SubcommandDefinition sub : group.getSubcommands()) {
                    String pathKey = subKey(group.getName(), sub.getName());
                    subs.put(pathKey, sub.getHandler());
                    indexOptions(group.getName(), sub.getName(), sub.getOptions(), ac);
                }
            }

            return new RoutedCommand(
                    extensionId,
                    generation,
                    def.getScope(),
                    def.getHandler().orElse(null),
                    Map.copyOf(subs),
                    Map.copyOf(ac));
        }

        private static void indexOptions(
                String group,
                String sub,
                List<CommandOption> options,
                Map<String, AutocompleteHandler> ac) {
            for (CommandOption opt : options) {
                if (opt.isAutocomplete() && opt.getAutocompleteHandler().isPresent()) {
                    ac.put(acKey(group, sub, opt.getName()), opt.getAutocompleteHandler().get());
                }
            }
        }
    }

    private volatile Map<ScopeKey, Map<String, RoutedCommand>> routes = Map.of();

    public void publishSnapshot(Map<ScopeKey, Map<String, RoutedCommand>> nextRoutes) {
        Objects.requireNonNull(nextRoutes, "nextRoutes must not be null");
        Map<ScopeKey, Map<String, RoutedCommand>> frozen = new HashMap<>(nextRoutes.size());
        for (Map.Entry<ScopeKey, Map<String, RoutedCommand>> entry : nextRoutes.entrySet()) {
            frozen.put(entry.getKey(), Map.copyOf(entry.getValue()));
        }
        this.routes = Map.copyOf(frozen);
    }

    public void clear() {
        this.routes = Map.of();
    }

    public Optional<ResolvedSlashRoute> resolveSlash(
            ScopeKey scope,
            String commandName,
            String subcommandGroup,
            String subcommandName) {
        Objects.requireNonNull(scope, "scope must not be null");
        if (commandName == null) {
            return Optional.empty();
        }
        Map<String, RoutedCommand> scopeMap = routes.get(scope);
        if (scopeMap == null) {
            return Optional.empty();
        }
        RoutedCommand cmd = scopeMap.get(commandName);
        if (cmd == null) {
            return Optional.empty();
        }
        if (subcommandName == null && subcommandGroup == null) {
            if (cmd.topLevelHandler == null) {
                return Optional.empty();
            }
            return Optional.of(new ResolvedSlashRoute(
                    cmd.extensionId, cmd.generation, cmd.commandScope, cmd.topLevelHandler));
        }
        if (subcommandName == null) {
            return Optional.empty();
        }
        String key = subKey(subcommandGroup == null ? "" : subcommandGroup, subcommandName);
        SlashCommandHandler subHandler = cmd.subcommandHandlers.get(key);
        if (subHandler == null) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedSlashRoute(
                cmd.extensionId, cmd.generation, cmd.commandScope, subHandler));
    }

    public Optional<ResolvedAutocompleteRoute> resolveAutocomplete(
            ScopeKey scope,
            String commandName,
            String subcommandGroup,
            String subcommandName,
            String focusedOptionName) {
        Objects.requireNonNull(scope, "scope must not be null");
        if (commandName == null || focusedOptionName == null) {
            return Optional.empty();
        }
        Map<String, RoutedCommand> scopeMap = routes.get(scope);
        if (scopeMap == null) {
            return Optional.empty();
        }
        RoutedCommand cmd = scopeMap.get(commandName);
        if (cmd == null) {
            return Optional.empty();
        }
        String group = subcommandGroup == null ? "" : subcommandGroup;
        String sub = subcommandName == null ? "" : subcommandName;
        AutocompleteHandler acHandler = cmd.autocompleteHandlers.get(acKey(group, sub, focusedOptionName));
        if (acHandler == null) {
            return Optional.empty();
        }
        return Optional.of(new ResolvedAutocompleteRoute(
                cmd.extensionId, cmd.generation, cmd.commandScope, acHandler));
    }

    private static String subKey(String group, String sub) {
        return group + '\0' + sub;
    }

    private static String acKey(String group, String sub, String option) {
        return group + '\0' + sub + '\0' + option;
    }
}
