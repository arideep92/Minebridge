package com.minebridge.core.command.sync;

import com.minebridge.api.command.AutocompleteHandler;
import com.minebridge.api.command.CommandOption;
import com.minebridge.api.command.SlashCommandDefinition;
import com.minebridge.api.command.SlashCommandHandler;
import com.minebridge.api.command.SubcommandDefinition;
import com.minebridge.api.command.SubcommandGroupDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Schema-only snapshot of a {@link SlashCommandDefinition} paired with its owning extension ID.
 *
 * <p>Replaces all {@link SlashCommandHandler} and {@link AutocompleteHandler} instances with
 * Core-owned static singletons so retained snapshots never leak extension handlers or classloaders.
 */
public final class SchemaSnapshot {

    private static final SlashCommandHandler CORE_MARKER_HANDLER =
            ctx -> CompletableFuture.completedFuture(null);
    private static final AutocompleteHandler CORE_MARKER_AUTOCOMPLETE =
            ctx -> CompletableFuture.completedFuture(null);

    private final String ownerExtensionId;
    private final SlashCommandDefinition schemaDefinition;
    private final int schemaHash;

    private SchemaSnapshot(String ownerExtensionId, SlashCommandDefinition schemaDefinition) {
        this.ownerExtensionId = Objects.requireNonNull(ownerExtensionId, "ownerExtensionId must not be null");
        this.schemaDefinition = Objects.requireNonNull(schemaDefinition, "schemaDefinition must not be null");
        this.schemaHash = schemaDefinition.schemaHashCode();
    }

    public static SchemaSnapshot of(String ownerExtensionId, SlashCommandDefinition source) {
        Objects.requireNonNull(source, "source must not be null");
        return new SchemaSnapshot(ownerExtensionId, stripHandlers(source));
    }

    public String getOwnerExtensionId() {
        return ownerExtensionId;
    }

    public SlashCommandDefinition getSchemaDefinition() {
        return schemaDefinition;
    }

    public String getCommandName() {
        return schemaDefinition.getName();
    }

    public int getSchemaHash() {
        return schemaHash;
    }

    public boolean schemaEquals(SchemaSnapshot other) {
        if (this == other) {
            return true;
        }
        if (other == null || this.schemaHash != other.schemaHash) {
            return false;
        }
        return this.schemaDefinition.schemaEquals(other.schemaDefinition);
    }

    public static boolean snapshotsSchemaEqual(List<SchemaSnapshot> left, List<SchemaSnapshot> right) {
        if (left == right) {
            return true;
        }
        if (left == null || right == null || left.size() != right.size()) {
            return false;
        }
        for (int i = 0; i < left.size(); i++) {
            if (!left.get(i).schemaEquals(right.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static SlashCommandDefinition stripHandlers(SlashCommandDefinition source) {
        SlashCommandDefinition.Builder builder = SlashCommandDefinition.builder()
                .name(source.getName())
                .description(source.getDescription())
                .nameLocalizations(source.getNameLocalizations())
                .descriptionLocalizations(source.getDescriptionLocalizations())
                .scope(source.getScope())
                .integrationTypes(source.getIntegrationTypes())
                .contexts(source.getContexts())
                .permissions(source.getPermissions());

        if (!source.getOptions().isEmpty()) {
            builder.options(stripOptionHandlers(source.getOptions()));
        }
        if (!source.getSubcommands().isEmpty()) {
            builder.subcommands(stripSubcommands(source.getSubcommands()));
        }
        if (!source.getSubcommandGroups().isEmpty()) {
            List<SubcommandGroupDefinition> groups = new ArrayList<>(source.getSubcommandGroups().size());
            for (SubcommandGroupDefinition group : source.getSubcommandGroups()) {
                groups.add(SubcommandGroupDefinition.builder()
                        .name(group.getName())
                        .description(group.getDescription())
                        .nameLocalizations(group.getNameLocalizations())
                        .descriptionLocalizations(group.getDescriptionLocalizations())
                        .subcommands(stripSubcommands(group.getSubcommands()))
                        .build());
            }
            builder.subcommandGroups(groups);
        }
        if (source.getHandler().isPresent()) {
            builder.handler(CORE_MARKER_HANDLER);
        }
        return builder.build();
    }

    private static List<SubcommandDefinition> stripSubcommands(List<SubcommandDefinition> source) {
        List<SubcommandDefinition> stripped = new ArrayList<>(source.size());
        for (SubcommandDefinition sub : source) {
            stripped.add(SubcommandDefinition.builder()
                    .name(sub.getName())
                    .description(sub.getDescription())
                    .nameLocalizations(sub.getNameLocalizations())
                    .descriptionLocalizations(sub.getDescriptionLocalizations())
                    .options(stripOptionHandlers(sub.getOptions()))
                    .handler(CORE_MARKER_HANDLER)
                    .build());
        }
        return stripped;
    }

    private static List<CommandOption> stripOptionHandlers(List<CommandOption> source) {
        List<CommandOption> stripped = new ArrayList<>(source.size());
        for (CommandOption opt : source) {
            CommandOption.Builder builder = CommandOption.builder()
                    .type(opt.getType())
                    .name(opt.getName())
                    .description(opt.getDescription())
                    .nameLocalizations(opt.getNameLocalizations())
                    .descriptionLocalizations(opt.getDescriptionLocalizations())
                    .required(opt.isRequired())
                    .autocomplete(opt.isAutocomplete());

            if (opt.isAutocomplete()) {
                builder.autocompleteHandler(CORE_MARKER_AUTOCOMPLETE);
            }
            if (!opt.getChoices().isEmpty()) {
                builder.choices(opt.getChoices());
            }
            opt.getMinIntegerValue().ifPresent(builder::minIntegerValue);
            opt.getMaxIntegerValue().ifPresent(builder::maxIntegerValue);
            opt.getMinNumberValue().ifPresent(builder::minNumberValue);
            opt.getMaxNumberValue().ifPresent(builder::maxNumberValue);
            opt.getMinLength().ifPresent(builder::minLength);
            opt.getMaxLength().ifPresent(builder::maxLength);
            if (!opt.getAllowedChannelTypes().isEmpty()) {
                builder.allowedChannelTypes(opt.getAllowedChannelTypes());
            }
            if (!opt.getAttachmentFileTypes().isEmpty()) {
                builder.attachmentFileTypes(opt.getAttachmentFileTypes());
            }
            stripped.add(builder.build());
        }
        return stripped;
    }
}
