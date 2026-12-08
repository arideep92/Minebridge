package com.minebridge.core.command.component;

import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.DiscordChannelType;
import com.minebridge.api.command.InteractionDeliveryException;
import com.minebridge.api.command.InteractionFailureReason;
import com.minebridge.api.command.MentionableTargetType;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.command.TokenState;
import com.minebridge.api.component.ActionRow;
import com.minebridge.api.component.ButtonDefinition;
import com.minebridge.api.component.ButtonStyle;
import com.minebridge.api.component.ChannelSelectMenu;
import com.minebridge.api.component.DiscordEmoji;
import com.minebridge.api.component.MentionableSelectMenu;
import com.minebridge.api.component.ModalDefinition;
import com.minebridge.api.component.RoleSelectMenu;
import com.minebridge.api.component.StringSelectMenu;
import com.minebridge.api.component.StringSelectOption;
import com.minebridge.api.component.TextInputField;
import com.minebridge.api.component.TextInputStyle;
import com.minebridge.api.component.UserSelectMenu;
import com.minebridge.core.command.dispatch.CoreInteractionResponder;
import com.minebridge.core.command.dispatch.InteractionTransport;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.interactions.modals.Modal;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComponentResponderAndSerializationTest {

    @Test
    void serializesAllButtonStylesSelectMenusAndModalsWithNamespacedIds() {
        List<ActionRow> rows = List.of(
                ActionRow.of(
                        ButtonDefinition.primary("b1", "Primary"),
                        ButtonDefinition.secondary("b2", "Secondary"),
                        ButtonDefinition.success("b3", "Success"),
                        ButtonDefinition.builder().style(ButtonStyle.DANGER).localId("b4")
                                .emoji(DiscordEmoji.unicode("🔥")).disabled(true).build(),
                        ButtonDefinition.link("https://example.com", "Docs")),
                ActionRow.of(StringSelectMenu.builder()
                        .localId("str1")
                        .placeholder("Pick")
                        .minValues(1).maxValues(2)
                        .addOption(StringSelectOption.builder()
                                .label("Opt 1").value("o1").description("First").defaultSelected(true).build())
                        .build()),
                ActionRow.of(UserSelectMenu.builder().localId("u1").defaultUserIds(List.of(10L)).build()),
                ActionRow.of(RoleSelectMenu.builder().localId("r1").defaultRoleIds(List.of(20L)).build()),
                ActionRow.of(ChannelSelectMenu.builder().localId("c1")
                        .channelTypes(Set.of(DiscordChannelType.GUILD_TEXT)).defaultChannelIds(List.of(30L)).build()));

        List<net.dv8tion.jda.api.interactions.components.ActionRow> jdaRows =
                JdaComponentSerializer.toJdaActionRows("ext-a", rows);
        assertEquals(5, jdaRows.size());

        List<Button> buttons = jdaRows.get(0).getButtons();
        assertEquals("mb:ext-a:b1", buttons.get(0).getId());
        assertEquals("mb:ext-a:b4", buttons.get(3).getId());
        assertTrue(buttons.get(3).isDisabled());
        assertNull(buttons.get(4).getId());
        assertEquals("https://example.com", buttons.get(4).getUrl());

        net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu jdaStr =
                (net.dv8tion.jda.api.interactions.components.selections.StringSelectMenu) jdaRows.get(1).getComponents().get(0);
        assertEquals("mb:ext-a:str1", jdaStr.getId());
        assertEquals(1, jdaStr.getOptions().size());

        EntitySelectMenu jdaChannel = (EntitySelectMenu) jdaRows.get(4).getComponents().get(0);
        assertEquals("mb:ext-a:c1", jdaChannel.getId());
        assertTrue(jdaChannel.getChannelTypes().contains(ChannelType.TEXT));

        List<net.dv8tion.jda.api.interactions.components.ActionRow> mentionableRows =
                JdaComponentSerializer.toJdaActionRows("ext-a", List.of(
                        ActionRow.of(MentionableSelectMenu.builder()
                                .localId("m1")
                                .defaultTargets(List.of(
                                        new MentionableSelectMenu.DefaultTarget(40L, MentionableTargetType.USER)))
                                .build())));
        assertEquals("mb:ext-a:m1",
                ((EntitySelectMenu) mentionableRows.get(0).getComponents().get(0)).getId());

        ModalDefinition modal = ModalDefinition.builder()
                .localId("ticket:new")
                .title("New Ticket")
                .addField(TextInputField.builder()
                        .localId("subj").label("Subject").style(TextInputStyle.SHORT)
                        .minLength(3).maxLength(50).placeholder("Enter subject").build())
                .build();
        Modal jdaModal = JdaComponentSerializer.toJdaModal("ext-a", modal);
        assertEquals("mb:ext-a:ticket:new", jdaModal.getId());
        assertEquals("New Ticket", jdaModal.getTitle());
        assertEquals(1, jdaModal.getComponents().size());

        assertThrows(IllegalStateException.class, () -> JdaComponentSerializer.toJdaModal(null, modal));
    }

    @Test
    void responderSupportsDeferEditFollowupAndTerminalShowModal() {
        RecordingTransport transport = new RecordingTransport();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, 1_000L, () -> 2_000L);
        List<InteractionFailureReason> failures = new ArrayList<>();
        responder.setDeliveryFailureObserver(failures::add);

        // deferEdit -> DEFERRED_EDIT -> sendFollowup allowed directly -> editOriginal -> REPLIED
        responder.deferEdit().toCompletableFuture().join();
        assertEquals(AcknowledgementState.DEFERRED_EDIT, responder.getAcknowledgementState());
        assertEquals(TokenState.ACTIVE, responder.getTokenState());
        assertThrows(IllegalStateException.class, () -> responder.reply(CommandReply.text("dup"), ResponseVisibility.EPHEMERAL));

        responder.sendFollowup(CommandReply.text("followup"), ResponseVisibility.EPHEMERAL).toCompletableFuture().join();
        responder.editOriginal(CommandReply.text("updated")).toCompletableFuture().join();
        assertEquals(AcknowledgementState.REPLIED, responder.getAcknowledgementState());
        assertEquals(1, transport.deferEditCalls);
        assertEquals(1, transport.followupCalls);
        assertEquals(1, transport.editCalls);

        // showModal -> MODAL_SHOWN (terminal for component interaction)
        RecordingTransport modalTransport = new RecordingTransport();
        CoreInteractionResponder modalResponder = new CoreInteractionResponder(modalTransport, 1_000L, () -> 2_000L);
        ModalDefinition modal = ModalDefinition.builder()
                .localId("m1").title("T")
                .addField(TextInputField.builder().localId("f1").label("L1").build())
                .build();
        modalResponder.showModal(modal).toCompletableFuture().join();
        assertEquals(AcknowledgementState.MODAL_SHOWN, modalResponder.getAcknowledgementState());
        assertThrows(IllegalStateException.class, () -> modalResponder.showModal(modal));
        assertThrows(IllegalStateException.class, () -> modalResponder.editOriginal(CommandReply.text("no")));
        assertThrows(IllegalStateException.class, () -> modalResponder.sendFollowup(CommandReply.text("no"), ResponseVisibility.EPHEMERAL));
        assertThrows(IllegalStateException.class, modalResponder::deleteOriginal);

        // Failed showModal (4xx) reverts to PENDING and notifies deliveryFailureObserver
        RecordingTransport failTransport = new RecordingTransport();
        failTransport.nextModalResult = InteractionTransport.TransportResult.definitiveError("400", null);
        CoreInteractionResponder failResponder = new CoreInteractionResponder(failTransport, 1_000L, () -> 2_000L);
        failResponder.setDeliveryFailureObserver(failures::add);
        CompletionException ex = assertThrows(CompletionException.class,
                () -> failResponder.showModal(modal).toCompletableFuture().join());
        assertTrue(ex.getCause() instanceof InteractionDeliveryException);
        assertEquals(AcknowledgementState.PENDING, failResponder.getAcknowledgementState());
        assertEquals(List.of(InteractionFailureReason.DISCORD_API_ERROR), failures);
    }

    private static final class RecordingTransport implements InteractionTransport {
        int deferEditCalls;
        int editCalls;
        int followupCalls;
        TransportResult nextModalResult = TransportResult.success();

        @Override public CompletableFuture<TransportResult> sendInitialReply(CommandReply r, ResponseVisibility v) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendDeferReply(ResponseVisibility v) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendDeferEdit() {
            deferEditCalls++;
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendShowModal(ModalDefinition modal) {
            return CompletableFuture.completedFuture(nextModalResult);
        }
        @Override public CompletableFuture<TransportResult> sendEditOriginal(CommandReply r) {
            editCalls++;
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendDeleteOriginal() {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendFollowup(CommandReply r, ResponseVisibility v) {
            followupCalls++;
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendAutocompleteChoices(List<CommandChoice> choices) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
    }
}
