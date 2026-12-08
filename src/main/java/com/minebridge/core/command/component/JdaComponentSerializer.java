package com.minebridge.core.command.component;

import com.minebridge.api.command.DiscordChannelType;
import com.minebridge.api.command.MentionableTargetType;
import com.minebridge.api.component.ActionRow;
import com.minebridge.api.component.ButtonDefinition;
import com.minebridge.api.component.ChannelSelectMenu;
import com.minebridge.api.component.DiscordEmoji;
import com.minebridge.api.component.MentionableSelectMenu;
import com.minebridge.api.component.MessageComponent;
import com.minebridge.api.component.ModalDefinition;
import com.minebridge.api.component.RoleSelectMenu;
import com.minebridge.api.component.SelectMenuDefinition;
import com.minebridge.api.component.StringSelectMenu;
import com.minebridge.api.component.StringSelectOption;
import com.minebridge.api.component.TextInputField;
import com.minebridge.api.component.TextInputStyle;
import com.minebridge.api.component.UserSelectMenu;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonStyle;
import net.dv8tion.jda.api.interactions.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.interactions.components.selections.SelectOption;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.modals.Modal;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Translates {@code MineBridge-API} Phase 3D immutable component and modal definitions into
 * JDA payloads, rewriting interactive {@code localId}s into {@code mb:<extensionId>:<localId>}.
 */
public final class JdaComponentSerializer {

    private JdaComponentSerializer() {
    }

    public static List<net.dv8tion.jda.api.interactions.components.ActionRow> toJdaActionRows(
            String extensionId, List<ActionRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<net.dv8tion.jda.api.interactions.components.ActionRow> result = new ArrayList<>(rows.size());
        for (ActionRow row : rows) {
            List<net.dv8tion.jda.api.interactions.components.ItemComponent> items = new ArrayList<>(
                    row.getComponents().size());
            for (MessageComponent component : row.getComponents()) {
                if (component instanceof ButtonDefinition button) {
                    items.add(toJdaButton(extensionId, button));
                } else if (component instanceof SelectMenuDefinition select) {
                    items.add(toJdaSelectMenu(extensionId, select));
                } else {
                    throw new IllegalArgumentException(
                            "Unsupported MessageComponent: " + component.getClass().getName());
                }
            }
            result.add(net.dv8tion.jda.api.interactions.components.ActionRow.of(items));
        }
        return List.copyOf(result);
    }

    public static Modal toJdaModal(String extensionId, ModalDefinition modal) {
        Objects.requireNonNull(modal, "modal must not be null");
        String wireId = requireExtensionWireId(extensionId, modal.getLocalId());
        Modal.Builder builder = Modal.create(wireId, modal.getTitle());
        for (TextInputField field : modal.getFields()) {
            net.dv8tion.jda.api.interactions.components.text.TextInputStyle jdaStyle =
                    field.getStyle() == TextInputStyle.PARAGRAPH
                            ? net.dv8tion.jda.api.interactions.components.text.TextInputStyle.PARAGRAPH
                            : net.dv8tion.jda.api.interactions.components.text.TextInputStyle.SHORT;
            TextInput.Builder input = TextInput.create(field.getLocalId(), field.getLabel(), jdaStyle)
                    .setRequiredRange(field.getMinLength(), field.getMaxLength())
                    .setRequired(field.isRequired());
            field.getValue().ifPresent(input::setValue);
            field.getPlaceholder().ifPresent(input::setPlaceholder);
            builder.addActionRow(input.build());
        }
        return builder.build();
    }

    private static Button toJdaButton(String extensionId, ButtonDefinition def) {
        Emoji emoji = def.getEmoji().map(JdaComponentSerializer::toJdaEmoji).orElse(null);
        Button button;
        if (def.getStyle() == com.minebridge.api.component.ButtonStyle.LINK) {
            String url = def.getUrl().orElseThrow();
            button = def.getLabel().isPresent()
                    ? Button.link(url, def.getLabel().get())
                    : Button.link(url, emoji);
        } else {
            String wireId = requireExtensionWireId(extensionId, def.getLocalId().orElseThrow());
            ButtonStyle jdaStyle = switch (def.getStyle()) {
                case PRIMARY -> ButtonStyle.PRIMARY;
                case SECONDARY -> ButtonStyle.SECONDARY;
                case SUCCESS -> ButtonStyle.SUCCESS;
                case DANGER -> ButtonStyle.DANGER;
                case LINK -> throw new IllegalStateException("Unreachable");
            };
            button = def.getLabel().isPresent()
                    ? Button.of(jdaStyle, wireId, def.getLabel().get())
                    : Button.of(jdaStyle, wireId, emoji);
        }
        if (emoji != null && def.getLabel().isPresent()) {
            button = button.withEmoji(emoji);
        }
        return def.isDisabled() ? button.asDisabled() : button;
    }

    private static net.dv8tion.jda.api.interactions.components.ItemComponent toJdaSelectMenu(
            String extensionId, SelectMenuDefinition def) {
        String wireId = requireExtensionWireId(extensionId, def.getLocalId());
        if (def instanceof StringSelectMenu ssm) {
            net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu.Builder b =
                    net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu.create(wireId)
                            .setRequiredRange(ssm.getMinValues(), ssm.getMaxValues())
                            .setDisabled(ssm.isDisabled());
            ssm.getPlaceholder().ifPresent(b::setPlaceholder);
            for (StringSelectOption opt : ssm.getOptions()) {
                SelectOption jdaOpt = SelectOption.of(opt.getLabel(), opt.getValue())
                        .withDefault(opt.isDefaultSelected());
                if (opt.getDescription().isPresent()) {
                    jdaOpt = jdaOpt.withDescription(opt.getDescription().get());
                }
                if (opt.getEmoji().isPresent()) {
                    jdaOpt = jdaOpt.withEmoji(toJdaEmoji(opt.getEmoji().get()));
                }
                b.addOptions(jdaOpt);
            }
            return b.build();
        }
        if (def instanceof UserSelectMenu usm) {
            EntitySelectMenu.Builder b = EntitySelectMenu.create(wireId, EntitySelectMenu.SelectTarget.USER)
                    .setRequiredRange(usm.getMinValues(), usm.getMaxValues())
                    .setDisabled(usm.isDisabled());
            usm.getPlaceholder().ifPresent(b::setPlaceholder);
            if (!usm.getDefaultUserIds().isEmpty()) {
                b.setDefaultValues(usm.getDefaultUserIds().stream()
                        .map(EntitySelectMenu.DefaultValue::user)
                        .toList());
            }
            return b.build();
        }
        if (def instanceof RoleSelectMenu rsm) {
            EntitySelectMenu.Builder b = EntitySelectMenu.create(wireId, EntitySelectMenu.SelectTarget.ROLE)
                    .setRequiredRange(rsm.getMinValues(), rsm.getMaxValues())
                    .setDisabled(rsm.isDisabled());
            rsm.getPlaceholder().ifPresent(b::setPlaceholder);
            if (!rsm.getDefaultRoleIds().isEmpty()) {
                b.setDefaultValues(rsm.getDefaultRoleIds().stream()
                        .map(EntitySelectMenu.DefaultValue::role)
                        .toList());
            }
            return b.build();
        }
        if (def instanceof ChannelSelectMenu csm) {
            EntitySelectMenu.Builder b = EntitySelectMenu.create(wireId, EntitySelectMenu.SelectTarget.CHANNEL)
                    .setRequiredRange(csm.getMinValues(), csm.getMaxValues())
                    .setDisabled(csm.isDisabled());
            csm.getPlaceholder().ifPresent(b::setPlaceholder);
            if (!csm.getChannelTypes().isEmpty()) {
                List<ChannelType> types = new ArrayList<>();
                for (DiscordChannelType dct : csm.getChannelTypes()) {
                    ChannelType ct = ChannelType.fromId(dct.getId());
                    if (ct != ChannelType.UNKNOWN) {
                        types.add(ct);
                    }
                }
                if (!types.isEmpty()) {
                    b.setChannelTypes(types);
                }
            }
            if (!csm.getDefaultChannelIds().isEmpty()) {
                b.setDefaultValues(csm.getDefaultChannelIds().stream()
                        .map(EntitySelectMenu.DefaultValue::channel)
                        .toList());
            }
            return b.build();
        }
        if (def instanceof MentionableSelectMenu msm) {
            EntitySelectMenu.Builder b = EntitySelectMenu.create(
                            wireId,
                            List.of(EntitySelectMenu.SelectTarget.USER, EntitySelectMenu.SelectTarget.ROLE))
                    .setRequiredRange(msm.getMinValues(), msm.getMaxValues())
                    .setDisabled(msm.isDisabled());
            msm.getPlaceholder().ifPresent(b::setPlaceholder);
            if (!msm.getDefaultTargets().isEmpty()) {
                List<EntitySelectMenu.DefaultValue> defaults = new ArrayList<>();
                for (MentionableSelectMenu.DefaultTarget target : msm.getDefaultTargets()) {
                    if (target.targetType() == MentionableTargetType.USER) {
                        defaults.add(EntitySelectMenu.DefaultValue.user(target.id()));
                    } else if (target.targetType() == MentionableTargetType.ROLE) {
                        defaults.add(EntitySelectMenu.DefaultValue.role(target.id()));
                    }
                }
                if (!defaults.isEmpty()) {
                    b.setDefaultValues(defaults);
                }
            }
            return b.build();
        }
        throw new IllegalArgumentException("Unsupported SelectMenuDefinition: " + def.getClass().getName());
    }

    private static Emoji toJdaEmoji(DiscordEmoji emoji) {
        if (emoji.isCustom()) {
            return Emoji.fromCustom(emoji.getName(), emoji.getCustomId().orElseThrow(), emoji.isAnimated());
        }
        return Emoji.fromUnicode(emoji.getName());
    }

    private static String requireExtensionWireId(String extensionId, String localId) {
        if (extensionId == null || extensionId.isBlank()) {
            throw new IllegalStateException("Cannot serialize interactive component without owning extensionId");
        }
        return ComponentWireIdCodec.encode(extensionId, localId);
    }
}
