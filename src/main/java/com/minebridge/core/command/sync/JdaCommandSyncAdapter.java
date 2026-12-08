package com.minebridge.core.command.sync;

import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.DiscordChannelType;
import com.minebridge.api.command.DiscordLocale;
import com.minebridge.api.command.IntegrationType;
import com.minebridge.api.command.InteractionContext;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.command.SubcommandGroupDefinition;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.restaction.CommandListUpdateAction;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDA 5.6.1 implementation of {@link DiscordCommandSyncAdapter} using non-blocking
 * {@code queue()} bulk-overwrite requests.
 */
public final class JdaCommandSyncAdapter implements DiscordCommandSyncAdapter {

    private static final Pattern ARRAY_INDEX_PATTERN = Pattern.compile("(?:^|\\s)(\\d+)(?:\\.|\\s|$)");

    private final Supplier<JDA> jdaSupplier;

    public JdaCommandSyncAdapter(Supplier<JDA> jdaSupplier) {
        this.jdaSupplier = Objects.requireNonNull(jdaSupplier, "jdaSupplier must not be null");
    }

    @Override
    public CompletableFuture<SyncOutcome> bulkOverwrite(
            ScopeKey scope, List<SlashCommandDefinition> commands) {
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(commands, "commands must not be null");

        JDA jda = jdaSupplier.get();
        if (jda == null) {
            return CompletableFuture.completedFuture(
                    SyncOutcome.transientFailure("JDA client is not currently available"));
        }

        List<CommandData> jdaCommands;
        try {
            jdaCommands = new ArrayList<>(commands.size());
            for (SlashCommandDefinition def : commands) {
                jdaCommands.add(toJdaCommand(def));
            }
        } catch (RuntimeException ex) {
            return CompletableFuture.completedFuture(
                    SyncOutcome.coreError("Failed to translate command definitions: " + ex.getMessage()));
        }

        CommandListUpdateAction action;
        if (scope.isGlobal()) {
            action = jda.updateCommands().addCommands(jdaCommands);
        } else {
            Guild guild = jda.getGuildById(scope.guildId());
            if (guild == null) {
                return CompletableFuture.completedFuture(
                        SyncOutcome.unknownGuild("Guild " + Long.toUnsignedString(scope.guildId())
                                + " is not available in JDA cache"));
            }
            action = guild.updateCommands().addCommands(jdaCommands);
        }

        CompletableFuture<SyncOutcome> future = new CompletableFuture<>();
        action.queue(
                ignored -> future.complete(SyncOutcome.success()),
                error -> future.complete(classifyError(error, commands)));
        return future;
    }

    static SyncOutcome classifyError(Throwable error, List<SlashCommandDefinition> commands) {
        if (error instanceof RateLimitedException rle) {
            return SyncOutcome.rateLimited(
                    "Rate limited by Discord: " + rle.getMessage(),
                    Math.max(0L, rle.getRetryAfter()));
        }
        if (error instanceof PermissionException pe) {
            return SyncOutcome.accessDenied("Discord permission failure: " + pe.getMessage());
        }
        if (error instanceof ErrorResponseException ere) {
            int code = ere.getErrorCode();
            int httpCode = ere.getResponse() != null ? ere.getResponse().code : -1;
            if (code == ErrorResponse.UNKNOWN_GUILD.getCode()) {
                return SyncOutcome.unknownGuild("Discord 10004 Unknown Guild: " + ere.getMessage());
            }
            if (code == ErrorResponse.MISSING_ACCESS.getCode() || httpCode == 403) {
                return SyncOutcome.accessDenied(
                        "Discord access denied (HTTP " + httpCode + ", code " + code + "): "
                                + ere.getMeaning());
            }
            if (httpCode == 429) {
                return SyncOutcome.rateLimited(
                        "Discord HTTP 429 rate limit: " + ere.getMeaning(), 1000L);
            }
            if (httpCode >= 400 && httpCode < 500) {
                Optional<String> offending = extractOffendingCommand(ere.getMessage(), commands);
                return SyncOutcome.invalidPayload(
                        offending,
                        "Discord rejected command payload (HTTP " + httpCode + ", code " + code + "): "
                                + ere.getMeaning());
            }
            return SyncOutcome.transientFailure(
                    "Discord server/transport error (HTTP " + httpCode + ", code " + code + "): "
                            + ere.getMeaning());
        }
        return SyncOutcome.transientFailure(
                "Transport or client failure: " + (error != null ? error.getMessage() : "unknown"));
    }

    private static Optional<String> extractOffendingCommand(
            String message, List<SlashCommandDefinition> commands) {
        if (message == null || commands.isEmpty()) {
            return Optional.empty();
        }
        Matcher matcher = ARRAY_INDEX_PATTERN.matcher(message);
        if (matcher.find()) {
            try {
                int index = Integer.parseInt(matcher.group(1));
                if (index >= 0 && index < commands.size()) {
                    return Optional.of(commands.get(index).getName());
                }
            } catch (NumberFormatException ignored) {
                // Fall through to empty attribution
            }
        }
        return Optional.empty();
    }

    static SlashCommandData toJdaCommand(SlashCommandDefinition def) {
        SlashCommandData data = Commands.slash(def.getName(), def.getDescription());
        if (!def.getNameLocalizations().isEmpty()) {
            data.setNameLocalizations(toJdaLocalizations(def.getNameLocalizations()));
        }
        if (!def.getDescriptionLocalizations().isEmpty()) {
            data.setDescriptionLocalizations(toJdaLocalizations(def.getDescriptionLocalizations()));
        }
        if (def.getPermissions().getDefaultMemberPermissions().isPresent()) {
            long bits = def.getPermissions().getDefaultMemberPermissions().get().toBigInteger().longValue();
            data.setDefaultPermissions(DefaultMemberPermissions.enabledFor(bits));
        }
        data.setNSFW(def.getPermissions().isNsfw());

        if (def.getScope().isGlobal()) {
            if (!def.getIntegrationTypes().isEmpty()) {
                EnumSet<net.dv8tion.jda.api.interactions.IntegrationType> jdaTypes =
                        EnumSet.noneOf(net.dv8tion.jda.api.interactions.IntegrationType.class);
                for (IntegrationType type : def.getIntegrationTypes()) {
                    jdaTypes.add(type == IntegrationType.USER_INSTALL
                            ? net.dv8tion.jda.api.interactions.IntegrationType.USER_INSTALL
                            : net.dv8tion.jda.api.interactions.IntegrationType.GUILD_INSTALL);
                }
                data.setIntegrationTypes(jdaTypes);
            }
            if (!def.getContexts().isEmpty()) {
                EnumSet<InteractionContextType> jdaContexts = EnumSet.noneOf(InteractionContextType.class);
                for (InteractionContext ctx : def.getContexts()) {
                    jdaContexts.add(switch (ctx) {
                        case GUILD -> InteractionContextType.GUILD;
                        case BOT_DM -> InteractionContextType.BOT_DM;
                        case PRIVATE_CHANNEL -> InteractionContextType.PRIVATE_CHANNEL;
                    });
                }
                data.setContexts(jdaContexts);
            }
        }

        if (!def.getOptions().isEmpty()) {
            data.addOptions(toJdaOptions(def.getOptions()));
        }
        if (!def.getSubcommands().isEmpty()) {
            data.addSubcommands(toJdaSubcommands(def.getSubcommands()));
        }
        if (!def.getSubcommandGroups().isEmpty()) {
            List<SubcommandGroupData> groups = new ArrayList<>(def.getSubcommandGroups().size());
            for (SubcommandGroupDefinition group : def.getSubcommandGroups()) {
                SubcommandGroupData gd = new SubcommandGroupData(group.getName(), group.getDescription());
                if (!group.getNameLocalizations().isEmpty()) {
                    gd.setNameLocalizations(toJdaLocalizations(group.getNameLocalizations()));
                }
                if (!group.getDescriptionLocalizations().isEmpty()) {
                    gd.setDescriptionLocalizations(toJdaLocalizations(group.getDescriptionLocalizations()));
                }
                gd.addSubcommands(toJdaSubcommands(group.getSubcommands()));
                groups.add(gd);
            }
            data.addSubcommandGroups(groups);
        }
        return data;
    }

    private static List<SubcommandData> toJdaSubcommands(List<SubcommandDefinition> subs) {
        List<SubcommandData> result = new ArrayList<>(subs.size());
        for (SubcommandDefinition sub : subs) {
            SubcommandData sd = new SubcommandData(sub.getName(), sub.getDescription());
            if (!sub.getNameLocalizations().isEmpty()) {
                sd.setNameLocalizations(toJdaLocalizations(sub.getNameLocalizations()));
            }
            if (!sub.getDescriptionLocalizations().isEmpty()) {
                sd.setDescriptionLocalizations(toJdaLocalizations(sub.getDescriptionLocalizations()));
            }
            if (!sub.getOptions().isEmpty()) {
                sd.addOptions(toJdaOptions(sub.getOptions()));
            }
            result.add(sd);
        }
        return result;
    }

    private static List<OptionData> toJdaOptions(List<CommandOption> options) {
        List<OptionData> result = new ArrayList<>(options.size());
        for (CommandOption opt : options) {
            OptionData od = new OptionData(
                    toJdaOptionType(opt.getType()),
                    opt.getName(),
                    opt.getDescription(),
                    opt.isRequired(),
                    opt.isAutocomplete());
            if (!opt.getNameLocalizations().isEmpty()) {
                od.setNameLocalizations(toJdaLocalizations(opt.getNameLocalizations()));
            }
            if (!opt.getDescriptionLocalizations().isEmpty()) {
                od.setDescriptionLocalizations(toJdaLocalizations(opt.getDescriptionLocalizations()));
            }
            opt.getMinIntegerValue().ifPresent(od::setMinValue);
            opt.getMaxIntegerValue().ifPresent(od::setMaxValue);
            opt.getMinNumberValue().ifPresent(od::setMinValue);
            opt.getMaxNumberValue().ifPresent(od::setMaxValue);
            opt.getMinLength().ifPresent(od::setMinLength);
            opt.getMaxLength().ifPresent(od::setMaxLength);

            if (!opt.getAllowedChannelTypes().isEmpty()) {
                Set<ChannelType> jdaChannels = EnumSet.noneOf(ChannelType.class);
                for (DiscordChannelType ct : opt.getAllowedChannelTypes()) {
                    ChannelType resolved = ChannelType.fromId(ct.getId());
                    if (resolved != ChannelType.UNKNOWN) {
                        jdaChannels.add(resolved);
                    }
                }
                if (!jdaChannels.isEmpty()) {
                    od.setChannelTypes(jdaChannels);
                }
            }
            if (!opt.getChoices().isEmpty()) {
                List<Command.Choice> jdaChoices = new ArrayList<>(opt.getChoices().size());
                for (CommandChoice choice : opt.getChoices()) {
                    Command.Choice jc = switch (choice) {
                        case CommandChoice.StringChoice sc -> new Command.Choice(sc.name(), sc.value());
                        case CommandChoice.IntegerChoice ic -> new Command.Choice(ic.name(), ic.value());
                        case CommandChoice.NumberChoice nc -> new Command.Choice(nc.name(), nc.value());
                    };
                    if (!choice.nameLocalizations().isEmpty()) {
                        jc.setNameLocalizations(toJdaLocalizations(choice.nameLocalizations()));
                    }
                    jdaChoices.add(jc);
                }
                od.addChoices(jdaChoices);
            }
            result.add(od);
        }
        return result;
    }

    private static OptionType toJdaOptionType(CommandOptionType type) {
        return switch (type) {
            case STRING -> OptionType.STRING;
            case INTEGER -> OptionType.INTEGER;
            case NUMBER -> OptionType.NUMBER;
            case BOOLEAN -> OptionType.BOOLEAN;
            case USER -> OptionType.USER;
            case CHANNEL -> OptionType.CHANNEL;
            case ROLE -> OptionType.ROLE;
            case MENTIONABLE -> OptionType.MENTIONABLE;
            case ATTACHMENT -> OptionType.ATTACHMENT;
        };
    }

    private static Map<net.dv8tion.jda.api.interactions.DiscordLocale, String> toJdaLocalizations(
            Map<DiscordLocale, String> source) {
        Map<net.dv8tion.jda.api.interactions.DiscordLocale, String> result =
                new LinkedHashMap<>(source.size());
        for (Map.Entry<DiscordLocale, String> entry : source.entrySet()) {
            net.dv8tion.jda.api.interactions.DiscordLocale jdaLocale =
                    net.dv8tion.jda.api.interactions.DiscordLocale.from(entry.getKey().getTag());
            if (jdaLocale != net.dv8tion.jda.api.interactions.DiscordLocale.UNKNOWN) {
                result.put(jdaLocale, entry.getValue());
            }
        }
        return result;
    }
}
