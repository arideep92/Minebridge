package com.minebridge.listener;

import com.minebridge.config.ConfigManager;
import com.minebridge.hook.LuckPermsHook;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatListenerTest {

    private static final String TEMPLATE = "**{player}**: {message}";
    private static final String TIMESTAMP = "2026-10-30T12:00:00Z";

    @Test
    void doesNotEnqueueEmptyChatContent() {
        List<String> sent = new ArrayList<>();

        assertFalse(ChatListener.relayIfNonBlank(
                TEMPLATE, "Alex", "", TIMESTAMP, sent::add));

        assertEquals(List.of(), sent);
    }

    @Test
    void doesNotEnqueueWhitespaceOnlyChatContent() {
        List<String> sent = new ArrayList<>();

        assertFalse(ChatListener.relayIfNonBlank(
                TEMPLATE, "Alex", " \t\r\n ", TIMESTAMP, sent::add));

        assertEquals(List.of(), sent);
    }

    @Test
    void relaysNormalTextWithExistingFormatting() {
        List<String> sent = new ArrayList<>();

        assertTrue(ChatListener.relayIfNonBlank(
                TEMPLATE, "Alex", "hello world", TIMESTAMP, sent::add));

        assertEquals(List.of("**Alex**: hello world"), sent);
    }

    @Test
    void acceptsSurroundingWhitespaceAndPreservesExistingFormatterBehavior() {
        List<String> sent = new ArrayList<>();

        assertTrue(ChatListener.relayIfNonBlank(
                TEMPLATE, "Alex", "  hello world  ", TIMESTAMP, sent::add));

        assertEquals(List.of("**Alex**: hello world"), sent);
    }

    @Test
    void doesNotEnqueueNullContent() {
        List<String> sent = new ArrayList<>();

        assertFalse(ChatListener.relayIfNonBlank(
                TEMPLATE, "Alex", null, TIMESTAMP, sent::add));

        assertEquals(List.of(), sent);
    }

    @Test
    void relaysChatWithServerAndPrefixPlaceholders() {
        List<String> sent = new ArrayList<>();

        assertTrue(ChatListener.relayIfNonBlank(
                "[{server}] {prefix}{player}: {message}",
                "Alex",
                "hello world",
                TIMESTAMP,
                "Survival",
                "[VIP] ",
                sent::add));

        assertEquals(List.of("[Survival] \\[VIP\\] Alex: hello world"), sent);
    }

    @Test
    void preventsRecursiveExpansionInRelayIfNonBlank() {
        List<String> sent = new ArrayList<>();

        assertTrue(ChatListener.relayIfNonBlank(
                "[{server}] **{player}**: {message}",
                "Alex",
                "I love {server} with {prefix}",
                TIMESTAMP,
                "SMP",
                "[Mod] ",
                sent::add));

        assertEquals(List.of("[SMP] **Alex**: I love {server} with {prefix}"), sent);
    }

    @Test
    void dispatchesAsyncPlayerAccessToTheMainThread() {
        AtomicInteger playerApiCalls = new AtomicInteger();
        Player player = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> {
                        playerApiCalls.incrementAndGet();
                        yield "Alex";
                    }
                    case "getUniqueId" -> {
                        playerApiCalls.incrementAndGet();
                        yield UUID.fromString("00000000-0000-0000-0000-000000000001");
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "Alex";
                    default -> null;
                });
        List<Runnable> scheduledTasks = new ArrayList<>();
        ChatListener listener = new ChatListener(
                null,
                null,
                null,
                new ConfigManager(null),
                new LuckPermsHook(() -> false, ignored -> ""),
                scheduledTasks::add);
        AsyncPlayerChatEvent event = new AsyncPlayerChatEvent(true, player, "hello", Set.of(player));

        listener.onPlayerChat(event);

        assertEquals(0, playerApiCalls.get());
        assertEquals(1, scheduledTasks.size());

        scheduledTasks.get(0).run();

        assertTrue(playerApiCalls.get() > 0);
    }

    @Test
    void doesNotScheduleCancelledAsyncChat() {
        List<Runnable> scheduledTasks = new ArrayList<>();
        ChatListener listener = new ChatListener(
                null,
                null,
                null,
                new ConfigManager(null),
                new LuckPermsHook(() -> false, ignored -> ""),
                scheduledTasks::add);
        Player player = (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[] {Player.class},
                (proxy, method, args) -> method.getName().equals("getUniqueId")
                        ? UUID.fromString("00000000-0000-0000-0000-000000000001")
                        : null);
        AsyncPlayerChatEvent event = new AsyncPlayerChatEvent(true, player, "hello", Set.of(player));
        event.setCancelled(true);

        listener.onPlayerChat(event);

        assertTrue(scheduledTasks.isEmpty());
    }
}
