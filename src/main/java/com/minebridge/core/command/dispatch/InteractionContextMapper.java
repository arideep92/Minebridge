package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.AutocompleteContext;
import com.minebridge.api.command.AutocompleteResponder;
import com.minebridge.api.command.CommandOptionType;
import com.minebridge.api.command.CommandOptionValue;
import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.DiscordAttachment;
import com.minebridge.api.command.DiscordChannel;
import com.minebridge.api.command.DiscordChannelType;
import com.minebridge.api.command.DiscordGuild;
import com.minebridge.api.command.DiscordLocale;
import com.minebridge.api.command.DiscordMember;
import com.minebridge.api.command.DiscordPermissions;
import com.minebridge.api.command.DiscordRole;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.FocusedOptionValue;
import com.minebridge.api.command.IntegrationType;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionContext;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.MentionableTargetType;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.component.ButtonInteractionContext;
import com.minebridge.api.component.ComponentResponder;
import com.minebridge.api.component.ModalSubmitContext;
import com.minebridge.api.component.SelectMenuInteractionContext;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.IMentionable;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Mentions;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion;
import net.dv8tion.jda.api.interactions.AutoCompleteQuery;
import net.dv8tion.jda.api.interactions.Interaction;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.SlashCommandInteraction;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.interactions.components.selections.EntitySelectInteraction;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Maps JDA slash-command and autocomplete interactions into immutable {@code MineBridge-API}
 * Phase 3B.1 DTOs and contexts.
 */
public final class InteractionContextMapper {

    private static final long MIN_SAFE_INTEGER = -9_007_199_254_740_991L;
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    private InteractionContextMapper() {
    }

    public static SlashCommandContext mapSlashContext(
            SlashCommandInteraction event,
            CommandScope scope,
            InteractionResponder responder) {
        long interactionId = event.getIdLong();
        String commandName = event.getName();
        Optional<String> subGroup = Optional.ofNullable(event.getSubcommandGroup());
        Optional<String> subName = Optional.ofNullable(event.getSubcommandName());
        Optional<IntegrationType> integrationType = mapIntegrationType(event);
        Optional<InteractionContext> interactionContext = mapInteractionContext(event.getContext());
        InteractionActor actor = mapActor(event.getUser(), event.getMember());
        Optional<DiscordGuild> guild = mapGuild(event.getGuild());
        Optional<DiscordChannel> channel = mapChannel(event.getChannel());
        String userLocaleTag = event.getUserLocale().getLocale();
        Optional<DiscordLocale> userLocale = parseKnownLocale(userLocaleTag);
        Optional<String> guildLocaleTag = event.isFromGuild()
                ? Optional.of(event.getGuildLocale().getLocale())
                : Optional.empty();
        Optional<DiscordLocale> guildLocale = guildLocaleTag.flatMap(InteractionContextMapper::parseKnownLocale);
        Instant createdAt = event.getTimeCreated().toInstant();

        Map<String, CommandOptionValue> options = new LinkedHashMap<>();
        for (OptionMapping mapping : event.getOptions()) {
            options.put(mapping.getName(), mapOption(mapping));
        }
        Map<String, CommandOptionValue> immutableOptions = Map.copyOf(options);

        return new MappedSlashCommandContext(
                interactionId,
                commandName,
                subGroup,
                subName,
                scope,
                integrationType,
                interactionContext,
                actor,
                guild,
                channel,
                userLocaleTag,
                userLocale,
                guildLocaleTag,
                guildLocale,
                createdAt,
                responder,
                immutableOptions);
    }

    public static AutocompleteContext mapAutocompleteContext(
            CommandAutoCompleteInteraction event,
            CommandScope scope,
            AutocompleteResponder responder) {
        return tryMapAutocompleteContext(event, scope, responder)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Invalid focused autocomplete value for option '" + event.getFocusedOption().getName() + "'"));
    }

    public static Optional<AutocompleteContext> tryMapAutocompleteContext(
            CommandAutoCompleteInteraction event,
            CommandScope scope,
            AutocompleteResponder responder) {
        AutoCompleteQuery focusedQuery = event.getFocusedOption();
        Optional<FocusedOptionValue> focusedOpt = tryMapFocusedOption(
                focusedQuery.getName(), focusedQuery.getType(), focusedQuery.getValue());
        if (focusedOpt.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(buildAutocompleteContext(event, scope, responder, focusedQuery, focusedOpt.get()));
    }

    private static AutocompleteContext buildAutocompleteContext(
            CommandAutoCompleteInteraction event,
            CommandScope scope,
            AutocompleteResponder responder,
            AutoCompleteQuery focusedQuery,
            FocusedOptionValue focused) {
        long interactionId = event.getIdLong();
        String commandName = event.getName();
        Optional<String> subGroup = Optional.ofNullable(event.getSubcommandGroup());
        Optional<String> subName = Optional.ofNullable(event.getSubcommandName());
        Optional<IntegrationType> integrationType = mapIntegrationType(event);
        Optional<InteractionContext> interactionContext = mapInteractionContext(event.getContext());
        InteractionActor actor = mapActor(event.getUser(), event.getMember());
        Optional<DiscordGuild> guild = mapGuild(event.getGuild());
        Optional<DiscordChannel> channel = mapChannel(event.getChannel());
        String userLocaleTag = event.getUserLocale().getLocale();
        Optional<DiscordLocale> userLocale = parseKnownLocale(userLocaleTag);
        Optional<String> guildLocaleTag = event.isFromGuild()
                ? Optional.of(event.getGuildLocale().getLocale())
                : Optional.empty();
        Optional<DiscordLocale> guildLocale = guildLocaleTag.flatMap(InteractionContextMapper::parseKnownLocale);
        Instant createdAt = event.getTimeCreated().toInstant();

        Map<String, CommandOptionValue> entered = new LinkedHashMap<>();
        for (OptionMapping mapping : event.getOptions()) {
            if (!mapping.getName().equals(focusedQuery.getName())) {
                entered.put(mapping.getName(), mapOption(mapping));
            }
        }
        Map<String, CommandOptionValue> immutableEntered = Map.copyOf(entered);

        return new MappedAutocompleteContext(
                interactionId,
                commandName,
                subGroup,
                subName,
                scope,
                integrationType,
                interactionContext,
                actor,
                guild,
                channel,
                userLocaleTag,
                userLocale,
                guildLocaleTag,
                guildLocale,
                createdAt,
                responder,
                focused,
                immutableEntered);
    }

    private static Optional<FocusedOptionValue> tryMapFocusedOption(AutoCompleteQuery query) {
        return tryMapFocusedOption(query.getName(), query.getType(), query.getValue());
    }

    static Optional<FocusedOptionValue> tryMapFocusedOption(String name, OptionType type, String rawValue) {
        return switch (type) {
            case INTEGER -> {
                if (rawValue == null || rawValue.isBlank()) {
                    yield Optional.of(new FocusedOptionValue.IntegerFocusedValue(name, 0L));
                }
                try {
                    long candidate = Long.parseLong(rawValue.trim());
                    if (candidate < MIN_SAFE_INTEGER || candidate > MAX_SAFE_INTEGER) {
                        yield Optional.empty();
                    }
                    yield Optional.of(new FocusedOptionValue.IntegerFocusedValue(name, candidate));
                } catch (NumberFormatException ignored) {
                    yield Optional.empty();
                }
            }
            case NUMBER -> {
                if (rawValue == null || rawValue.isBlank()) {
                    yield Optional.of(new FocusedOptionValue.NumberFocusedValue(name, 0.0d));
                }
                try {
                    double candidate = Double.parseDouble(rawValue.trim());
                    if (!Double.isFinite(candidate)) {
                        yield Optional.empty();
                    }
                    yield Optional.of(new FocusedOptionValue.NumberFocusedValue(name, candidate));
                } catch (NumberFormatException ignored) {
                    yield Optional.empty();
                }
            }
            default -> Optional.of(new FocusedOptionValue.StringFocusedValue(
                    name, rawValue != null ? rawValue : ""));
        };
    }

    private static CommandOptionValue mapOption(OptionMapping mapping) {
        String name = mapping.getName();
        return switch (mapping.getType()) {
            case STRING -> new CommandOptionValue.StringValue(name, mapping.getAsString());
            case INTEGER -> new CommandOptionValue.IntegerValue(name, mapping.getAsLong());
            case NUMBER -> new CommandOptionValue.NumberValue(name, mapping.getAsDouble());
            case BOOLEAN -> new CommandOptionValue.BooleanValue(name, mapping.getAsBoolean());
            case USER -> {
                User u = mapping.getAsUser();
                Member m = mapping.getAsMember();
                DiscordUser du = mapUser(u);
                Optional<DiscordMember> dm = m != null ? Optional.of(mapMember(m)) : Optional.empty();
                yield new CommandOptionValue.UserValue(name, u.getIdLong(), Optional.of(du), dm);
            }
            case CHANNEL -> {
                GuildChannelUnion ch = mapping.getAsChannel();
                DiscordChannel dc = new DiscordChannel(
                        ch.getIdLong(),
                        Optional.ofNullable(ch.getName()),
                        DiscordChannelType.of(ch.getType().getId()));
                yield new CommandOptionValue.ChannelValue(name, ch.getIdLong(), Optional.of(dc));
            }
            case ROLE -> {
                Role r = mapping.getAsRole();
                DiscordRole dr = new DiscordRole(r.getIdLong(), r.getName(), r.getPosition());
                yield new CommandOptionValue.RoleValue(name, r.getIdLong(), Optional.of(dr));
            }
            case MENTIONABLE -> {
                IMentionable ment = mapping.getAsMentionable();
                if (ment instanceof Member m) {
                    yield new CommandOptionValue.MentionableValue(
                            name,
                            m.getIdLong(),
                            MentionableTargetType.USER,
                            Optional.of(mapUser(m.getUser())),
                            Optional.of(mapMember(m)),
                            Optional.empty());
                } else if (ment instanceof User u) {
                    yield new CommandOptionValue.MentionableValue(
                            name,
                            u.getIdLong(),
                            MentionableTargetType.USER,
                            Optional.of(mapUser(u)),
                            Optional.empty(),
                            Optional.empty());
                } else if (ment instanceof Role r) {
                    yield new CommandOptionValue.MentionableValue(
                            name,
                            r.getIdLong(),
                            MentionableTargetType.ROLE,
                            Optional.empty(),
                            Optional.empty(),
                            Optional.of(new DiscordRole(r.getIdLong(), r.getName(), r.getPosition())));
                } else {
                    yield new CommandOptionValue.MentionableValue(
                            name,
                            ment.getIdLong(),
                            MentionableTargetType.UNKNOWN,
                            Optional.empty(),
                            Optional.empty(),
                            Optional.empty());
                }
            }
            case ATTACHMENT -> {
                Message.Attachment att = mapping.getAsAttachment();
                DiscordAttachment da = new DiscordAttachment(
                        att.getIdLong(),
                        att.getFileName(),
                        att.getUrl(),
                        att.getSize(),
                        Optional.ofNullable(att.getContentType()));
                yield new CommandOptionValue.AttachmentValue(name, da);
            }
            default -> new CommandOptionValue.StringValue(name, mapping.getAsString());
        };
    }

    private static InteractionActor mapActor(User user, Member member) {
        return new InteractionActor(
                mapUser(user),
                member != null ? Optional.of(mapMember(member)) : Optional.empty());
    }

    private static DiscordUser mapUser(User user) {
        return new DiscordUser(
                user.getIdLong(),
                user.getName(),
                Optional.ofNullable(user.getGlobalName()),
                user.isBot());
    }

    private static DiscordMember mapMember(Member member) {
        Set<Long> roleIds = new LinkedHashSet<>();
        for (Role role : member.getRoles()) {
            roleIds.add(role.getIdLong());
        }
        long rawPerms = net.dv8tion.jda.api.Permission.getRaw(member.getPermissions());
        DiscordPermissions perms = DiscordPermissions.fromBigInteger(BigInteger.valueOf(rawPerms));
        Instant joinedAt = member.hasTimeJoined() ? member.getTimeJoined().toInstant() : null;
        return new DiscordMember(
                member.getGuild().getIdLong(),
                Optional.ofNullable(member.getNickname()),
                roleIds,
                Optional.of(perms),
                Optional.ofNullable(joinedAt));
    }

    private static Optional<DiscordGuild> mapGuild(Guild guild) {
        if (guild == null) {
            return Optional.empty();
        }
        return Optional.of(new DiscordGuild(guild.getIdLong(), Optional.ofNullable(guild.getName())));
    }

    private static Optional<DiscordChannel> mapChannel(MessageChannel channel) {
        if (channel == null) {
            return Optional.empty();
        }
        return Optional.of(new DiscordChannel(
                channel.getIdLong(),
                Optional.ofNullable(channel.getName()),
                DiscordChannelType.of(channel.getType().getId())));
    }

    private static Optional<IntegrationType> mapIntegrationType(Interaction interaction) {
        var owners = interaction.getIntegrationOwners();
        if (owners == null) {
            return Optional.empty();
        }
        if (owners.isGuildIntegration()) {
            return Optional.of(IntegrationType.GUILD_INSTALL);
        }
        if (owners.isUserIntegration()) {
            return Optional.of(IntegrationType.USER_INSTALL);
        }
        return Optional.empty();
    }

    private static Optional<InteractionContext> mapInteractionContext(InteractionContextType ctx) {
        if (ctx == null || ctx == InteractionContextType.UNKNOWN) {
            return Optional.empty();
        }
        return switch (ctx) {
            case GUILD -> Optional.of(InteractionContext.GUILD);
            case BOT_DM -> Optional.of(InteractionContext.BOT_DM);
            case PRIVATE_CHANNEL -> Optional.of(InteractionContext.PRIVATE_CHANNEL);
            default -> Optional.empty();
        };
    }

    private static Optional<DiscordLocale> parseKnownLocale(String tag) {
        if (tag == null || tag.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(DiscordLocale.fromTag(tag));
        } catch (IllegalArgumentException ignored) {
            return Optional.empty();
        }
    }

    public static CommandOptionType toApiOptionType(OptionType type) {
        return switch (type) {
            case STRING -> CommandOptionType.STRING;
            case INTEGER -> CommandOptionType.INTEGER;
            case NUMBER -> CommandOptionType.NUMBER;
            case BOOLEAN -> CommandOptionType.BOOLEAN;
            case USER -> CommandOptionType.USER;
            case CHANNEL -> CommandOptionType.CHANNEL;
            case ROLE -> CommandOptionType.ROLE;
            case MENTIONABLE -> CommandOptionType.MENTIONABLE;
            case ATTACHMENT -> CommandOptionType.ATTACHMENT;
            default -> CommandOptionType.STRING;
        };
    }

    public static ButtonInteractionContext mapButtonContext(
            ButtonInteraction event,
            String localId,
            String matchedRoute,
            ComponentResponder responder) {
        String userLocaleTag = event.getUserLocale().getLocale();
        Optional<String> guildLocaleTag = event.isFromGuild()
                ? Optional.of(event.getGuildLocale().getLocale())
                : Optional.empty();
        return new MappedButtonInteractionContext(
                event.getIdLong(),
                localId,
                matchedRoute,
                event.getMessage().getIdLong(),
                mapIntegrationType(event),
                mapInteractionContext(event.getContext()),
                mapActor(event.getUser(), event.getMember()),
                mapGuild(event.getGuild()),
                mapChannel(event.getChannel()),
                userLocaleTag,
                parseKnownLocale(userLocaleTag),
                guildLocaleTag,
                guildLocaleTag.flatMap(InteractionContextMapper::parseKnownLocale),
                event.getTimeCreated().toInstant(),
                responder);
    }

    public static SelectMenuInteractionContext mapStringSelectContext(
            StringSelectInteraction event,
            String localId,
            String matchedRoute,
            ComponentResponder responder) {
        String userLocaleTag = event.getUserLocale().getLocale();
        Optional<String> guildLocaleTag = event.isFromGuild()
                ? Optional.of(event.getGuildLocale().getLocale())
                : Optional.empty();
        return new MappedSelectMenuInteractionContext(
                event.getIdLong(),
                localId,
                matchedRoute,
                event.getMessage().getIdLong(),
                mapIntegrationType(event),
                mapInteractionContext(event.getContext()),
                mapActor(event.getUser(), event.getMember()),
                mapGuild(event.getGuild()),
                mapChannel(event.getChannel()),
                userLocaleTag,
                parseKnownLocale(userLocaleTag),
                guildLocaleTag,
                guildLocaleTag.flatMap(InteractionContextMapper::parseKnownLocale),
                event.getTimeCreated().toInstant(),
                responder,
                List.copyOf(event.getValues()),
                List.of(),
                List.of(),
                List.of(),
                List.of());
    }

    public static SelectMenuInteractionContext mapEntitySelectContext(
            EntitySelectInteraction event,
            String localId,
            String matchedRoute,
            ComponentResponder responder) {
        String userLocaleTag = event.getUserLocale().getLocale();
        Optional<String> guildLocaleTag = event.isFromGuild()
                ? Optional.of(event.getGuildLocale().getLocale())
                : Optional.empty();

        List<String> rawValues = new ArrayList<>();
        for (IMentionable m : event.getValues()) {
            rawValues.add(m.getId());
        }

        Mentions mentions = event.getMentions();
        List<DiscordUser> users = mentions != null
                ? mentions.getUsers().stream().map(InteractionContextMapper::mapUser).toList()
                : List.of();
        List<DiscordMember> members = mentions != null
                ? mentions.getMembers().stream().map(InteractionContextMapper::mapMember).toList()
                : List.of();
        List<DiscordRole> roles = mentions != null
                ? mentions.getRoles().stream()
                        .map(r -> new DiscordRole(r.getIdLong(), r.getName(), r.getPosition()))
                        .toList()
                : List.of();
        List<DiscordChannel> channels = mentions != null
                ? mentions.getChannels().stream()
                        .map(InteractionContextMapper::mapGuildChannel)
                        .toList()
                : List.of();

        return new MappedSelectMenuInteractionContext(
                event.getIdLong(),
                localId,
                matchedRoute,
                event.getMessage().getIdLong(),
                mapIntegrationType(event),
                mapInteractionContext(event.getContext()),
                mapActor(event.getUser(), event.getMember()),
                mapGuild(event.getGuild()),
                mapChannel(event.getChannel()),
                userLocaleTag,
                parseKnownLocale(userLocaleTag),
                guildLocaleTag,
                guildLocaleTag.flatMap(InteractionContextMapper::parseKnownLocale),
                event.getTimeCreated().toInstant(),
                responder,
                List.copyOf(rawValues),
                List.copyOf(users),
                List.copyOf(members),
                List.copyOf(roles),
                List.copyOf(channels));
    }

    public static ModalSubmitContext mapModalContext(
            ModalInteraction event,
            String localId,
            String matchedRoute,
            InteractionResponder responder) {
        String userLocaleTag = event.getUserLocale().getLocale();
        Optional<String> guildLocaleTag = event.isFromGuild()
                ? Optional.of(event.getGuildLocale().getLocale())
                : Optional.empty();
        Map<String, String> orderedValues = new LinkedHashMap<>();
        for (ModalMapping mapping : event.getValues()) {
            orderedValues.put(mapping.getId(), mapping.getAsString());
        }
        return new MappedModalSubmitContext(
                event.getIdLong(),
                localId,
                matchedRoute,
                Collections.unmodifiableMap(orderedValues),
                mapIntegrationType(event),
                mapInteractionContext(event.getContext()),
                mapActor(event.getUser(), event.getMember()),
                mapGuild(event.getGuild()),
                mapChannel(event.getChannel()),
                userLocaleTag,
                parseKnownLocale(userLocaleTag),
                guildLocaleTag,
                guildLocaleTag.flatMap(InteractionContextMapper::parseKnownLocale),
                event.getTimeCreated().toInstant(),
                responder);
    }

    private static DiscordChannel mapGuildChannel(GuildChannel ch) {
        return new DiscordChannel(
                ch.getIdLong(),
                Optional.ofNullable(ch.getName()),
                DiscordChannelType.of(ch.getType().getId()));
    }

    private record MappedSlashCommandContext(
            long getInteractionId,
            String getCommandName,
            Optional<String> getSubcommandGroup,
            Optional<String> getSubcommandName,
            CommandScope getScope,
            Optional<IntegrationType> getIntegrationType,
            Optional<InteractionContext> getInteractionContext,
            InteractionActor getActor,
            Optional<DiscordGuild> getGuild,
            Optional<DiscordChannel> getChannel,
            String getInteractionLocaleTag,
            Optional<DiscordLocale> getInteractionLocale,
            Optional<String> getGuildLocaleTag,
            Optional<DiscordLocale> getGuildLocale,
            Instant getCreatedAt,
            InteractionResponder getResponder,
            Map<String, CommandOptionValue> getOptions) implements SlashCommandContext {
    }

    private record MappedAutocompleteContext(
            long getInteractionId,
            String getCommandName,
            Optional<String> getSubcommandGroup,
            Optional<String> getSubcommandName,
            CommandScope getScope,
            Optional<IntegrationType> getIntegrationType,
            Optional<InteractionContext> getInteractionContext,
            InteractionActor getActor,
            Optional<DiscordGuild> getGuild,
            Optional<DiscordChannel> getChannel,
            String getInteractionLocaleTag,
            Optional<DiscordLocale> getInteractionLocale,
            Optional<String> getGuildLocaleTag,
            Optional<DiscordLocale> getGuildLocale,
            Instant getCreatedAt,
            AutocompleteResponder getResponder,
            FocusedOptionValue getFocusedOption,
            Map<String, CommandOptionValue> getEnteredOptions) implements AutocompleteContext {
    }

    private record MappedButtonInteractionContext(
            long getInteractionId,
            String getComponentId,
            String getMatchedRoute,
            long getMessageId,
            Optional<IntegrationType> getIntegrationType,
            Optional<InteractionContext> getInteractionContext,
            InteractionActor getActor,
            Optional<DiscordGuild> getGuild,
            Optional<DiscordChannel> getChannel,
            String getInteractionLocaleTag,
            Optional<DiscordLocale> getInteractionLocale,
            Optional<String> getGuildLocaleTag,
            Optional<DiscordLocale> getGuildLocale,
            Instant getCreatedAt,
            ComponentResponder getResponder) implements ButtonInteractionContext {
    }

    private record MappedSelectMenuInteractionContext(
            long getInteractionId,
            String getComponentId,
            String getMatchedRoute,
            long getMessageId,
            Optional<IntegrationType> getIntegrationType,
            Optional<InteractionContext> getInteractionContext,
            InteractionActor getActor,
            Optional<DiscordGuild> getGuild,
            Optional<DiscordChannel> getChannel,
            String getInteractionLocaleTag,
            Optional<DiscordLocale> getInteractionLocale,
            Optional<String> getGuildLocaleTag,
            Optional<DiscordLocale> getGuildLocale,
            Instant getCreatedAt,
            ComponentResponder getResponder,
            List<String> getSelectedValues,
            List<DiscordUser> getSelectedUsers,
            List<DiscordMember> getSelectedMembers,
            List<DiscordRole> getSelectedRoles,
            List<DiscordChannel> getSelectedChannels) implements SelectMenuInteractionContext {
    }

    private record MappedModalSubmitContext(
            long getInteractionId,
            String getModalId,
            String getMatchedRoute,
            Map<String, String> getValues,
            Optional<IntegrationType> getIntegrationType,
            Optional<InteractionContext> getInteractionContext,
            InteractionActor getActor,
            Optional<DiscordGuild> getGuild,
            Optional<DiscordChannel> getChannel,
            String getInteractionLocaleTag,
            Optional<DiscordLocale> getInteractionLocale,
            Optional<String> getGuildLocaleTag,
            Optional<DiscordLocale> getGuildLocale,
            Instant getCreatedAt,
            InteractionResponder getResponder) implements ModalSubmitContext {
        @Override
        public Optional<String> getValue(String fieldId) {
            return Optional.ofNullable(getValues.get(fieldId));
        }
    }
}
