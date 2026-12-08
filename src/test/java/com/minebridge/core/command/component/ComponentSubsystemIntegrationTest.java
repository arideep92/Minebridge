package com.minebridge.core.command.component;

import com.minebridge.api.IntegrationMode;
import com.minebridge.api.command.AcknowledgementState;
import com.minebridge.api.command.CommandChoice;
import com.minebridge.api.command.CommandReply;
import com.minebridge.api.command.DiscordChannel;
import com.minebridge.api.command.DiscordChannelType;
import com.minebridge.api.command.DiscordGuild;
import com.minebridge.api.command.DiscordLocale;
import com.minebridge.api.command.DiscordMember;
import com.minebridge.api.command.DiscordRole;
import com.minebridge.api.command.DiscordUser;
import com.minebridge.api.command.InteractionActor;
import com.minebridge.api.command.InteractionResponder;
import com.minebridge.api.command.ResponseVisibility;
import com.minebridge.api.component.ActionRow;
import com.minebridge.api.component.ButtonDefinition;
import com.minebridge.api.component.ButtonInteractionContext;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.component.ComponentResponder;
import com.minebridge.api.component.ComponentRouteMatch;
import com.minebridge.api.component.ModalDefinition;
import com.minebridge.api.component.ModalSubmitContext;
import com.minebridge.api.component.SelectMenuInteractionContext;
import com.minebridge.api.component.TextInputField;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeCapability;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.core.command.dispatch.CoreInteractionResponder;
import com.minebridge.core.command.dispatch.ExtensionDispatchGate;
import com.minebridge.core.command.dispatch.InteractionContextMapper;
import com.minebridge.core.command.dispatch.InteractionDispatcher;
import com.minebridge.core.command.dispatch.InteractionTransport;
import com.minebridge.core.command.resilience.ExtensionHealthMonitor;
import com.minebridge.core.command.sync.SyncOutcome;
import net.dv8tion.jda.api.entities.IMentionable;
import net.dv8tion.jda.api.entities.Mentions;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonInteraction;
import net.dv8tion.jda.api.interactions.components.selections.EntitySelectInteraction;
import net.dv8tion.jda.api.interactions.components.selections.StringSelectInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalInteraction;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComponentSubsystemIntegrationTest {

    @TempDir
    Path tempDir;

    @Test
    void capabilityGatingFullComponentLifecycleDispatchReloadAndShutdown() throws Exception {
        CommandSubsystem subsystem = new CommandSubsystem(
                "1.4.3",
                () -> IntegrationMode.BOT,
                tempDir.resolve("extensions"),
                Logger.getLogger("MineBridgeComponentTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, cmds) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                0L,
                System::nanoTime);

        ExtensionDescriptor noCapDesc = ExtensionDescriptor.builder()
                .id("no-cap")
                .name("No Cap")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();
        AtomicReference<Throwable> capError = new AtomicReference<>();
        subsystem.getBootstrap().register(noCapDesc, new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                try {
                    context.getComponents();
                } catch (Throwable t) {
                    capError.set(t);
                }
            }
            @Override public void onExtensionReload(MineBridgeExtensionContext context) {}
            @Override public void onExtensionDisable() {}
        });

        ExtensionDescriptor extDesc = ExtensionDescriptor.builder()
                .id("ticket-ext")
                .name("Ticket Ext")
                .version("1.0.0")
                .minimumApiVersion(CommandSubsystem.SUPPORTED_API_VERSION)
                .build();

        AtomicInteger buttonCount = new AtomicInteger();
        AtomicReference<String> lastTicketId = new AtomicReference<>();
        AtomicReference<String> lastModalSubject = new AtomicReference<>();
        AtomicReference<List<String>> lastSelectValues = new AtomicReference<>();
        CountDownLatch slowStarted = new CountDownLatch(1);
        CompletableFuture<Void> slowStage = new CompletableFuture<>();

        MineBridgeExtension ticketExt = new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {
                ComponentRegistrar reg = context.getComponents();
                reg.registerButton("ticket:open:", ComponentRouteMatch.PREFIX, ctx -> {
                    buttonCount.incrementAndGet();
                    lastTicketId.set(ctx.getComponentId().substring("ticket:open:".length()));
                    return ctx.getResponder().showModal(ModalDefinition.builder()
                            .localId("ticket:modal")
                            .title("Open Ticket")
                            .addField(TextInputField.builder().localId("subject").label("Subject").build())
                            .build());
                });
                reg.registerModal("ticket:modal", ComponentRouteMatch.EXACT, ctx -> {
                    lastModalSubject.set(ctx.getValue("subject").orElse(""));
                    return ctx.getResponder().reply(
                            CommandReply.builder()
                                    .addActionRow(ActionRow.of(ButtonDefinition.primary("ticket:open:2", "Reopen")))
                                    .build(),
                            ResponseVisibility.EPHEMERAL);
                });
                reg.registerSelectMenu("ticket:assign", ComponentRouteMatch.EXACT, ctx -> {
                    lastSelectValues.set(ctx.getSelectedValues());
                    return ctx.getResponder().deferEdit()
                            .thenCompose(v -> ctx.getResponder().editOriginal(CommandReply.text("Assigned!")));
                });
                reg.registerButton("ticket:boom", ComponentRouteMatch.EXACT, ctx -> {
                    throw new IllegalStateException("handler boom");
                });
                reg.registerButton("ticket:slow", ComponentRouteMatch.EXACT, ctx -> {
                    slowStarted.countDown();
                    return slowStage;
                });
            }

            @Override
            public void onExtensionReload(MineBridgeExtensionContext context) {
                context.getComponents().registerButton("ticket:v2", ComponentRouteMatch.EXACT,
                        ctx -> ctx.getResponder().reply(CommandReply.text("v2"), ResponseVisibility.EPHEMERAL));
            }

            @Override
            public void onExtensionDisable() {
            }
        };

        subsystem.getBootstrap().register(extDesc, ticketExt, MineBridgeCapability.INTERACTIVE_COMPONENTS);
        subsystem.enableExtensions();

        assertTrue(capError.get() instanceof IllegalStateException);

        // 1. Unknown, malformed, and cross-extension IDs are safely rejected without handler invocation
        RecordingEmergency unknownEm = new RecordingEmergency();
        CountDownLatch unknownDone = new CountDownLatch(2);
        unknownEm.onUnavailable = unknownDone::countDown;
        subsystem.getDispatcher().dispatchButton(createButtonRequest(
                101L, "not-minebridge", new RecordingTransport(), unknownEm));
        subsystem.getDispatcher().dispatchButton(createButtonRequest(
                102L, "mb:no-cap:ticket:open:1", new RecordingTransport(), unknownEm));
        assertTrue(unknownDone.await(2, TimeUnit.SECONDS));
        assertEquals(0, buttonCount.get());

        // 2. Button -> showModal + duplicate interactionId deduplication
        RecordingTransport btnTransport = new RecordingTransport();
        CountDownLatch btnDone = new CountDownLatch(1);
        btnTransport.onModal = btnDone::countDown;
        subsystem.getDispatcher().dispatchButton(createButtonRequest(
                201L, "mb:ticket-ext:ticket:open:42", btnTransport, new RecordingEmergency()));
        subsystem.getDispatcher().dispatchButton(createButtonRequest(
                201L, "mb:ticket-ext:ticket:open:42", btnTransport, new RecordingEmergency())); // duplicate
        assertTrue(btnDone.await(2, TimeUnit.SECONDS));
        assertEquals(1, buttonCount.get());
        assertEquals("42", lastTicketId.get());
        assertEquals("ticket-ext", btnTransport.boundExtensionId);
        assertEquals("ticket:modal", btnTransport.lastModal.getLocalId());

        // 3. Modal submit -> component-only reply
        RecordingTransport modalTransport = new RecordingTransport();
        CountDownLatch modalDone = new CountDownLatch(1);
        modalTransport.onInitial = modalDone::countDown;
        subsystem.getDispatcher().dispatchModal(createModalRequest(
                202L, "mb:ticket-ext:ticket:modal", Map.of("subject", "Lag issue"), modalTransport));
        assertTrue(modalDone.await(2, TimeUnit.SECONDS));
        assertEquals("Lag issue", lastModalSubject.get());
        assertEquals("", modalTransport.lastReply.getContent());
        assertEquals(1, modalTransport.lastReply.getComponents().size());

        // 4. Select menu -> deferEdit + editOriginal
        RecordingTransport selTransport = new RecordingTransport();
        CountDownLatch selDone = new CountDownLatch(1);
        selTransport.onEdit = selDone::countDown;
        subsystem.getDispatcher().dispatchSelectMenu(createSelectRequest(
                203L, "mb:ticket-ext:ticket:assign", List.of("opt-a", "opt-b"), selTransport));
        assertTrue(selDone.await(2, TimeUnit.SECONDS));
        assertEquals(List.of("opt-a", "opt-b"), lastSelectValues.get());
        assertEquals("Assigned!", selTransport.lastEdit.getContent());

        // 5. Handler exception -> fallback sent, handler failure recorded, delivery failure not incremented
        RecordingTransport boomTransport = new RecordingTransport();
        CountDownLatch boomDone = new CountDownLatch(1);
        boomTransport.onInitial = boomDone::countDown;
        subsystem.getDispatcher().dispatchButton(createButtonRequest(
                204L, "mb:ticket-ext:ticket:boom", boomTransport, new RecordingEmergency()));
        assertTrue(boomDone.await(2, TimeUnit.SECONDS));
        subsystem.getDispatcher().getOrCreateGate("ticket-ext").awaitDrain(TimeUnit.SECONDS.toNanos(2));
        assertEquals(1L, subsystem.getMetrics().getHandlerFailures());
        assertEquals(0L, subsystem.getMetrics().getDeliveryFailures());

        // 6. In-flight straggler + reload + shutdown
        RecordingTransport slowTransport = new RecordingTransport();
        subsystem.getDispatcher().dispatchButton(createButtonRequest(
                205L, "mb:ticket-ext:ticket:slow", slowTransport, new RecordingEmergency()));
        assertTrue(slowStarted.await(2, TimeUnit.SECONDS));

        Map<String, Integer> stragglers = subsystem.shutdown(() -> {});
        assertEquals(1, stragglers.get("ticket-ext"));
        assertEquals(ExtensionHealthMonitor.ExtensionHealthState.DISABLED,
                subsystem.getHealthMonitor().getHealthState("ticket-ext"));
        assertTrue(subsystem.getComponentRouter().resolveButton("ticket-ext", "ticket:open:42").isEmpty());

        // Late completion after shutdown releases permit safely
        slowStage.complete(null);
        ExtensionDispatchGate gate = subsystem.getDispatcher().getOrCreateGate("ticket-ext");
        assertTrue(gate.awaitDrain(TimeUnit.SECONDS.toNanos(2)));
        assertEquals(0, gate.getSlashInFlight());
    }

    @Test
    void mapsJdaButtonStringSelectEntitySelectAndModalContextsWithoutLeakingJda() {
        User jdaUser = (User) Proxy.newProxyInstance(
                User.class.getClassLoader(), new Class<?>[]{User.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 11L;
                    case "getId" -> "11";
                    case "getName" -> "steve";
                    case "getGlobalName" -> "Steve";
                    case "isBot" -> false;
                    default -> null;
                });
        Role jdaRole = (Role) Proxy.newProxyInstance(
                Role.class.getClassLoader(), new Class<?>[]{Role.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 22L;
                    case "getId" -> "22";
                    case "getName" -> "Mods";
                    case "getPosition" -> 3;
                    default -> null;
                });
        TextChannel jdaChannel = (TextChannel) Proxy.newProxyInstance(
                TextChannel.class.getClassLoader(),
                new Class<?>[]{
                        TextChannel.class,
                        net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion.class,
                        net.dv8tion.jda.api.entities.channel.unions.GuildChannelUnion.class
                },
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 33L;
                    case "getId" -> "33";
                    case "getName" -> "general";
                    case "getType" -> ChannelType.TEXT;
                    default -> null;
                });
        Message jdaMessage = (Message) Proxy.newProxyInstance(
                Message.class.getClassLoader(), new Class<?>[]{Message.class},
                (p, m, a) -> "getIdLong".equals(m.getName()) ? 999L : null);
        Mentions mentions = (Mentions) Proxy.newProxyInstance(
                Mentions.class.getClassLoader(), new Class<?>[]{Mentions.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUsers" -> List.of(jdaUser);
                    case "getMembers" -> List.of();
                    case "getRoles" -> List.of(jdaRole);
                    case "getChannels" -> List.of(jdaChannel);
                    default -> List.of();
                });

        CoreInteractionResponder responder = new CoreInteractionResponder(
                new RecordingTransport(), 1_000L, System::nanoTime);

        ButtonInteraction btnEvent = (ButtonInteraction) Proxy.newProxyInstance(
                ButtonInteraction.class.getClassLoader(), new Class<?>[]{ButtonInteraction.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 1L;
                    case "getMessage" -> jdaMessage;
                    case "getUser" -> jdaUser;
                    case "getChannel" -> jdaChannel;
                    case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.ENGLISH_US;
                    case "getContext" -> InteractionContextType.GUILD;
                    case "getTimeCreated" -> OffsetDateTime.now();
                    case "isFromGuild" -> false;
                    default -> null;
                });
        ButtonInteractionContext btnCtx = InteractionContextMapper.mapButtonContext(
                btnEvent, "btn:1", "btn:", responder);
        assertEquals("btn:1", btnCtx.getComponentId());
        assertEquals("btn:", btnCtx.getMatchedRoute());
        assertEquals(999L, btnCtx.getMessageId());

        StringSelectInteraction strEvent = (StringSelectInteraction) Proxy.newProxyInstance(
                StringSelectInteraction.class.getClassLoader(), new Class<?>[]{StringSelectInteraction.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 2L;
                    case "getMessage" -> jdaMessage;
                    case "getUser" -> jdaUser;
                    case "getChannel" -> jdaChannel;
                    case "getValues" -> List.of("v1", "v2");
                    case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.ENGLISH_US;
                    case "getContext" -> InteractionContextType.GUILD;
                    case "getTimeCreated" -> OffsetDateTime.now();
                    case "isFromGuild" -> false;
                    default -> null;
                });
        SelectMenuInteractionContext strCtx = InteractionContextMapper.mapStringSelectContext(
                strEvent, "str", "str", responder);
        assertEquals(List.of("v1", "v2"), strCtx.getSelectedValues());

        EntitySelectInteraction entEvent = (EntitySelectInteraction) Proxy.newProxyInstance(
                EntitySelectInteraction.class.getClassLoader(), new Class<?>[]{EntitySelectInteraction.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 3L;
                    case "getMessage" -> jdaMessage;
                    case "getUser" -> jdaUser;
                    case "getChannel" -> jdaChannel;
                    case "getValues" -> List.<IMentionable>of(jdaUser, jdaRole, jdaChannel);
                    case "getMentions" -> mentions;
                    case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.ENGLISH_US;
                    case "getContext" -> InteractionContextType.GUILD;
                    case "getTimeCreated" -> OffsetDateTime.now();
                    case "isFromGuild" -> false;
                    default -> null;
                });
        SelectMenuInteractionContext entCtx = InteractionContextMapper.mapEntitySelectContext(
                entEvent, "ent", "ent", responder);
        assertEquals(List.of("11", "22", "33"), entCtx.getSelectedValues());
        assertEquals(11L, entCtx.getSelectedUsers().get(0).id());
        assertEquals(22L, entCtx.getSelectedRoles().get(0).id());
        assertEquals(33L, entCtx.getSelectedChannels().get(0).id());

        ModalMapping map1 = createModalMapping("f1", "hello");
        ModalMapping map2 = createModalMapping("f2", "world");
        ModalInteraction modalEvent = (ModalInteraction) Proxy.newProxyInstance(
                ModalInteraction.class.getClassLoader(), new Class<?>[]{ModalInteraction.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getIdLong" -> 4L;
                    case "getUser" -> jdaUser;
                    case "getChannel" -> jdaChannel;
                    case "getValues" -> List.of(map1, map2);
                    case "getUserLocale" -> net.dv8tion.jda.api.interactions.DiscordLocale.ENGLISH_US;
                    case "getContext" -> InteractionContextType.GUILD;
                    case "getTimeCreated" -> OffsetDateTime.now();
                    case "isFromGuild" -> false;
                    default -> null;
                });
        ModalSubmitContext modalCtx = InteractionContextMapper.mapModalContext(
                modalEvent, "mod", "mod", responder);
        assertEquals(List.of("f1", "f2"), new ArrayList<>(modalCtx.getValues().keySet()));
        assertEquals("hello", modalCtx.getValue("f1").orElseThrow());
        assertThrows(UnsupportedOperationException.class, () -> modalCtx.getValues().put("x", "y"));
    }

    private static ModalMapping createModalMapping(String id, String value) {
        try {
            return (ModalMapping) ModalMapping.class.getConstructors()[0].newInstance(
                    net.dv8tion.jda.api.utils.data.DataObject.empty()
                            .put("custom_id", id)
                            .put("type", 4)
                            .put("value", value));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static InteractionDispatcher.ComponentRequest<ButtonInteractionContext> createButtonRequest(
            long id, String wireId, RecordingTransport transport, InteractionDispatcher.EmergencyResponder emergency) {
        long now = System.nanoTime();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, now, System::nanoTime);
        return new InteractionDispatcher.ComponentRequest<>() {
            @Override public long interactionId() { return id; }
            @Override public String wireCustomId() { return wireId; }
            @Override public long receivedNanos() { return now; }
            @Override public ComponentResponder responder() { return responder; }
            @Override public ButtonInteractionContext buildContext(String localId, String matchedRoute) {
                return new ButtonInteractionContext() {
                    @Override public long getInteractionId() { return id; }
                    @Override public String getComponentId() { return localId; }
                    @Override public String getMatchedRoute() { return matchedRoute; }
                    @Override public long getMessageId() { return 10L; }
                    @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
                    @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
                    @Override public InteractionActor getActor() {
                        return new InteractionActor(new DiscordUser(1L, "u", Optional.empty(), false), Optional.empty());
                    }
                    @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
                    @Override public Optional<DiscordChannel> getChannel() { return Optional.empty(); }
                    @Override public String getInteractionLocaleTag() { return "en-US"; }
                    @Override public Optional<DiscordLocale> getInteractionLocale() { return Optional.of(DiscordLocale.ENGLISH_US); }
                    @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
                    @Override public Optional<DiscordLocale> getGuildLocale() { return Optional.empty(); }
                    @Override public Instant getCreatedAt() { return Instant.EPOCH; }
                    @Override public ComponentResponder getResponder() { return responder; }
                };
            }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() { return emergency; }
        };
    }

    private static InteractionDispatcher.ComponentRequest<SelectMenuInteractionContext> createSelectRequest(
            long id, String wireId, List<String> values, RecordingTransport transport) {
        long now = System.nanoTime();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, now, System::nanoTime);
        return new InteractionDispatcher.ComponentRequest<>() {
            @Override public long interactionId() { return id; }
            @Override public String wireCustomId() { return wireId; }
            @Override public long receivedNanos() { return now; }
            @Override public ComponentResponder responder() { return responder; }
            @Override public SelectMenuInteractionContext buildContext(String localId, String matchedRoute) {
                return new SelectMenuInteractionContext() {
                    @Override public List<String> getSelectedValues() { return values; }
                    @Override public List<DiscordUser> getSelectedUsers() { return List.of(); }
                    @Override public List<DiscordMember> getSelectedMembers() { return List.of(); }
                    @Override public List<DiscordRole> getSelectedRoles() { return List.of(); }
                    @Override public List<DiscordChannel> getSelectedChannels() { return List.of(); }
                    @Override public long getInteractionId() { return id; }
                    @Override public String getComponentId() { return localId; }
                    @Override public String getMatchedRoute() { return matchedRoute; }
                    @Override public long getMessageId() { return 10L; }
                    @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
                    @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
                    @Override public InteractionActor getActor() {
                        return new InteractionActor(new DiscordUser(1L, "u", Optional.empty(), false), Optional.empty());
                    }
                    @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
                    @Override public Optional<DiscordChannel> getChannel() { return Optional.empty(); }
                    @Override public String getInteractionLocaleTag() { return "en-US"; }
                    @Override public Optional<DiscordLocale> getInteractionLocale() { return Optional.of(DiscordLocale.ENGLISH_US); }
                    @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
                    @Override public Optional<DiscordLocale> getGuildLocale() { return Optional.empty(); }
                    @Override public Instant getCreatedAt() { return Instant.EPOCH; }
                    @Override public ComponentResponder getResponder() { return responder; }
                };
            }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() { return new RecordingEmergency(); }
        };
    }

    private static InteractionDispatcher.ModalRequest createModalRequest(
            long id, String wireId, Map<String, String> values, RecordingTransport transport) {
        long now = System.nanoTime();
        CoreInteractionResponder responder = new CoreInteractionResponder(transport, now, System::nanoTime);
        return new InteractionDispatcher.ModalRequest() {
            @Override public long interactionId() { return id; }
            @Override public String wireCustomId() { return wireId; }
            @Override public long receivedNanos() { return now; }
            @Override public InteractionResponder responder() { return responder; }
            @Override public ModalSubmitContext buildContext(String localId, String matchedRoute) {
                return new ModalSubmitContext() {
                    @Override public long getInteractionId() { return id; }
                    @Override public String getModalId() { return localId; }
                    @Override public String getMatchedRoute() { return matchedRoute; }
                    @Override public Map<String, String> getValues() { return values; }
                    @Override public Optional<String> getValue(String fieldId) { return Optional.ofNullable(values.get(fieldId)); }
                    @Override public Optional<com.minebridge.api.command.IntegrationType> getIntegrationType() { return Optional.empty(); }
                    @Override public Optional<com.minebridge.api.command.InteractionContext> getInteractionContext() { return Optional.empty(); }
                    @Override public InteractionActor getActor() {
                        return new InteractionActor(new DiscordUser(1L, "u", Optional.empty(), false), Optional.empty());
                    }
                    @Override public Optional<DiscordGuild> getGuild() { return Optional.empty(); }
                    @Override public Optional<DiscordChannel> getChannel() { return Optional.empty(); }
                    @Override public String getInteractionLocaleTag() { return "en-US"; }
                    @Override public Optional<DiscordLocale> getInteractionLocale() { return Optional.of(DiscordLocale.ENGLISH_US); }
                    @Override public Optional<String> getGuildLocaleTag() { return Optional.empty(); }
                    @Override public Optional<DiscordLocale> getGuildLocale() { return Optional.empty(); }
                    @Override public Instant getCreatedAt() { return Instant.EPOCH; }
                    @Override public InteractionResponder getResponder() { return responder; }
                };
            }
            @Override public InteractionDispatcher.EmergencyResponder emergencyResponder() { return new RecordingEmergency(); }
        };
    }

    private static final class RecordingEmergency implements InteractionDispatcher.EmergencyResponder {
        volatile Runnable onUnavailable = () -> {};
        @Override public void sendUnavailable() { onUnavailable.run(); }
        @Override public void sendBusy() {}
        @Override public void sendEmptyAutocomplete() {}
    }

    private static final class RecordingTransport implements InteractionTransport {
        volatile String boundExtensionId;
        volatile CommandReply lastReply;
        volatile CommandReply lastEdit;
        volatile ModalDefinition lastModal;
        volatile Runnable onInitial = () -> {};
        volatile Runnable onEdit = () -> {};
        volatile Runnable onModal = () -> {};

        @Override public void bindExtensionId(String extensionId) { this.boundExtensionId = extensionId; }
        @Override public CompletableFuture<TransportResult> sendInitialReply(CommandReply r, ResponseVisibility v) {
            this.lastReply = r;
            onInitial.run();
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendDeferReply(ResponseVisibility v) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendDeferEdit() {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendShowModal(ModalDefinition modal) {
            this.lastModal = modal;
            onModal.run();
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendEditOriginal(CommandReply r) {
            this.lastEdit = r;
            onEdit.run();
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendDeleteOriginal() {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendFollowup(CommandReply r, ResponseVisibility v) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
        @Override public CompletableFuture<TransportResult> sendAutocompleteChoices(List<CommandChoice> choices) {
            return CompletableFuture.completedFuture(TransportResult.success());
        }
    }
}
