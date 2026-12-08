package com.minebridge.core.command.dispatch;

import com.minebridge.api.command.CommandScope;
import com.minebridge.api.command.SlashCommandContext;
import com.minebridge.api.command.AutocompleteContext;
import com.minebridge.core.command.sync.ScopeKey;
import net.dv8tion.jda.api.events.interaction.command.CommandAutoCompleteInteractionEvent;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.commands.CommandAutoCompleteInteraction;

import java.util.Collections;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * JDA event listener that captures {@code System.nanoTime()} immediately on receipt and
 * hands slash-command and autocomplete interactions off to {@link InteractionDispatcher}
 * without blocking JDA event threads.
 */
public final class DiscordInteractionListener extends ListenerAdapter {

    private final InteractionDispatcher dispatcher;
    private final LongSupplier nanoTimeSource;

    public DiscordInteractionListener(InteractionDispatcher dispatcher) {
        this(dispatcher, System::nanoTime);
    }

    public DiscordInteractionListener(InteractionDispatcher dispatcher, LongSupplier nanoTimeSource) {
        this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher must not be null");
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
    }

    @Override
    public void onSlashCommandInteraction(SlashCommandInteractionEvent event) {
        long receivedNanos = nanoTimeSource.getAsLong();
        ScopeKey scopeKey = event.isGuildCommand() && event.getGuild() != null
                ? ScopeKey.guild(event.getGuild().getIdLong())
                : ScopeKey.global();
        CommandScope apiScope = scopeKey.isGlobal()
                ? CommandScope.global()
                : CommandScope.guild(scopeKey.guildId());

        JdaInteractionTransport transport = new JdaInteractionTransport((IReplyCallback) event);
        CoreInteractionResponder responder = new CoreInteractionResponder(
                transport, receivedNanos, nanoTimeSource);
        SlashCommandContext context = InteractionContextMapper.mapSlashContext(event, apiScope, responder);

        dispatcher.dispatchSlash(new InteractionDispatcher.SlashRequest() {
            @Override
            public long interactionId() {
                return event.getIdLong();
            }

            @Override
            public ScopeKey scopeKey() {
                return scopeKey;
            }

            @Override
            public String commandName() {
                return event.getName();
            }

            @Override
            public String subcommandGroup() {
                return event.getSubcommandGroup();
            }

            @Override
            public String subcommandName() {
                return event.getSubcommandName();
            }

            @Override
            public long receivedNanos() {
                return receivedNanos;
            }

            @Override
            public SlashCommandContext context() {
                return context;
            }

            @Override
            public InteractionDispatcher.EmergencyResponder emergencyResponder() {
                return createEmergencyResponder(event, null);
            }
        });
    }

    @Override
    public void onCommandAutoCompleteInteraction(CommandAutoCompleteInteractionEvent event) {
        long receivedNanos = nanoTimeSource.getAsLong();
        long ackDeadlineNanos = receivedNanos
                + (InteractionDispatcher.SLASH_ACK_DEADLINE_NANOS
                - InteractionDispatcher.AUTOCOMPLETE_SAFETY_MARGIN_NANOS);
        ScopeKey scopeKey = event.isGuildCommand() && event.getGuild() != null
                ? ScopeKey.guild(event.getGuild().getIdLong())
                : ScopeKey.global();
        CommandScope apiScope = scopeKey.isGlobal()
                ? CommandScope.global()
                : CommandScope.guild(scopeKey.guildId());

        JdaInteractionTransport transport = new JdaInteractionTransport((CommandAutoCompleteInteraction) event);
        CoreAutocompleteResponder responder = new CoreAutocompleteResponder(
                transport,
                InteractionContextMapper.toApiOptionType(event.getFocusedOption().getType()),
                ackDeadlineNanos,
                nanoTimeSource);
        Optional<AutocompleteContext> mappedContext = InteractionContextMapper.tryMapAutocompleteContext(
                event, apiScope, responder);
        if (mappedContext.isEmpty()) {
            createEmergencyResponder(null, event).sendEmptyAutocomplete();
            return;
        }
        AutocompleteContext context = mappedContext.get();

        dispatcher.dispatchAutocomplete(new InteractionDispatcher.AutocompleteRequest() {
            @Override
            public long interactionId() {
                return event.getIdLong();
            }

            @Override
            public ScopeKey scopeKey() {
                return scopeKey;
            }

            @Override
            public String commandName() {
                return event.getName();
            }

            @Override
            public String subcommandGroup() {
                return event.getSubcommandGroup();
            }

            @Override
            public String subcommandName() {
                return event.getSubcommandName();
            }

            @Override
            public String focusedOptionName() {
                return event.getFocusedOption().getName();
            }

            @Override
            public long receivedNanos() {
                return receivedNanos;
            }

            @Override
            public AutocompleteContext context() {
                return context;
            }

            @Override
            public InteractionDispatcher.EmergencyResponder emergencyResponder() {
                return createEmergencyResponder(null, event);
            }
        });
    }

    private static InteractionDispatcher.EmergencyResponder createEmergencyResponder(
            SlashCommandInteractionEvent slashEvent,
            CommandAutoCompleteInteractionEvent autocompleteEvent) {
        return new InteractionDispatcher.EmergencyResponder() {
            @Override
            public void sendUnavailable() {
                if (slashEvent != null) {
                    slashEvent.reply("This command is currently unavailable.")
                            .setEphemeral(true)
                            .queue(ignored -> {}, error -> {});
                }
            }

            @Override
            public void sendBusy() {
                if (slashEvent != null) {
                    slashEvent.reply("Server is currently busy; please try again shortly.")
                            .setEphemeral(true)
                            .queue(ignored -> {}, error -> {});
                }
            }

            @Override
            public void sendEmptyAutocomplete() {
                if (autocompleteEvent != null) {
                    autocompleteEvent.replyChoices(Collections.emptyList())
                            .queue(ignored -> {}, error -> {});
                }
            }
        };
    }
}
