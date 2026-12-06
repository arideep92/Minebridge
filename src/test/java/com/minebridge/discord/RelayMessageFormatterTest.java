package com.minebridge.discord;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RelayMessageFormatterTest {

    @Test
    void removesMinecraftFormattingAndLineControlsButPreservesUnicode() {
        assertEquals(
                "Player: Hello 😀 🌉",
                RelayMessageFormatter.formatForDiscord(
                        "{player}: {message}",
                        "§aPlayer",
                        "§x§f§f§0§0§a§aHello\n😀 🌉"));
    }

    @Test
    void neutralizesMassMentionsAndLeavesOtherTextReadable() {
        String formatted = RelayMessageFormatter.formatForDiscord(
                "{player}: {message}",
                "Server",
                "@everyone @HERE <@12345678901234567>");

        assertEquals(
                "Server: @\u200Beveryone @\u200BHERE \\<@12345678901234567\\>",
                formatted);
    }

    @Test
    void escapesUserSuppliedDiscordMarkdownWithoutTouchingTemplateFormatting() {
        assertEquals(
                "**Player**: \\*bold\\* \\[link\\]\\(https://example.invalid\\)",
                RelayMessageFormatter.formatForDiscord(
                        "**{player}**: {message}",
                        "Player",
                        "*bold* [link](https://example.invalid)"));
    }

    @Test
    void placeholdersAreExpandedOnceSoUserTextCannotInjectTemplateFields() {
        assertEquals(
                "{message}: actual",
                RelayMessageFormatter.formatForDiscord(
                        "{player}: {message}", "{message}", "actual"));
        assertEquals(
                "Name: {player}",
                RelayMessageFormatter.formatForMinecraft(
                        "{player}: {message}", "Name", "{player}"));
    }

    @Test
    void formatsDiscordIdentityFieldsAndFixedUtcTimestampWithoutRecursiveExpansion() {
        assertEquals(
                "Effective | Display 😀 | account_name | says {username} at "
                        + "2026-10-29T09:38:41Z",
                RelayMessageFormatter.formatForMinecraft(
                        "{player} | {display_name} | {username} | {message} at {timestamp}",
                        "Effective",
                        "Display 😀",
                        "account_name",
                        "says {username}",
                        "2026-10-29T09:38:41Z"));
    }

    @Test
    void formatsJoinAndLeaveTemplatesWithSuppliedTimestamp() {
        String timestamp = "2026-10-29T09:38:41Z";

        assertEquals(
                "🟢 Alex joined at " + timestamp,
                RelayMessageFormatter.formatForDiscord(
                        "🟢 {player} joined at {timestamp}",
                        "Alex",
                        "",
                        timestamp));
        assertEquals(
                "🔴 Alex left at " + timestamp,
                RelayMessageFormatter.formatForDiscord(
                        "🔴 {player} left at {timestamp}",
                        "Alex",
                        "",
                        timestamp));
    }

    @Test
    void substitutesTimestampOnceAndEscapesUserSuppliedDiscordText() {
        assertEquals(
                "**Alex**: {timestamp} @\u200Beveryone at 2026-10-29T09:38:41Z",
                RelayMessageFormatter.formatForDiscord(
                        "**{player}**: {message} at {timestamp}",
                        "Alex",
                        "{timestamp} @everyone",
                        "2026-10-29T09:38:41Z"));
    }

    @Test
    void rejectsBlankAndOversizedContentWithoutTruncating() {
        assertEquals("", RelayMessageFormatter.sanitizeText(null));
        assertEquals("", RelayMessageFormatter.sanitizeText(" \t\n "));
        assertTrue(RelayMessageFormatter.isWithinDiscordLimit(
                "😀".repeat(RelayMessageFormatter.MAX_MESSAGE_LENGTH / 2)));
        assertFalse(RelayMessageFormatter.isWithinDiscordLimit(
                "x".repeat(RelayMessageFormatter.MAX_MESSAGE_LENGTH + 1)));
        assertEquals(
                RelayMessageFormatter.MAX_MESSAGE_LENGTH + 1,
                RelayMessageFormatter.formatForDiscord(
                        "{message}", "", "x".repeat(
                                RelayMessageFormatter.MAX_MESSAGE_LENGTH + 1)).length());
    }

    @Test
    void removesUnpairedHighAndLowSurrogates() {
        assertEquals("beforeafter",
                RelayMessageFormatter.sanitizeText("before\uD800after"));
        assertEquals("beforeafter",
                RelayMessageFormatter.sanitizeText("before\uDC00after"));
    }

    @Test
    void preservesValidSurrogatePairsAndOtherUnicode() {
        String text = "café \uD83D\uDE00 🌉";

        assertEquals(text, RelayMessageFormatter.sanitizeText(text));
        assertEquals(text, RelayMessageFormatter.formatForDiscord("{message}", "", text));
    }

    @Test
    void removesMalformedSurrogatesFromMixedUnicodeWithoutDamagingValidPairs() {
        assertEquals(
                "A\uD83D\uDE00éB",
                RelayMessageFormatter.sanitizeText(
                        "A\uD800\uD83D\uDE00é\uDC00B"));
    }

    @Test
    void formatsServerAndPrefixPlaceholdersInDiscordAndMinecraft() {
        String discord = RelayMessageFormatter.formatForDiscord(
                "[{server}] {prefix}{player}: {message}",
                "Alex",
                "Hello!",
                "2026-11-20T12:00:00Z",
                "Survival",
                "[Admin] ");
        assertEquals("[Survival] \\[Admin\\] Alex: Hello!", discord);

        String minecraft = RelayMessageFormatter.formatForMinecraft(
                "[{server}] {prefix}{player}: {message}",
                "Alex",
                "AlexDisplay",
                "alex_user",
                "Hello!",
                "2026-11-20T12:00:00Z",
                "Survival",
                "[Admin] ");
        assertEquals("[Survival] [Admin] Alex: Hello!", minecraft);
    }

    @Test
    void defaultsServerToMinecraftServerWhenOmittedOrBlank() {
        String formatted = RelayMessageFormatter.formatForDiscord(
                "[{server}] **{player}**: {message}",
                "Alex",
                "Hello",
                "2026-11-20T12:00:00Z",
                "",
                "");
        assertEquals("[Minecraft Server] **Alex**: Hello", formatted);

        String nullServer = RelayMessageFormatter.formatForDiscord(
                "[{server}] **{player}**: {message}",
                "Alex",
                "Hello",
                "2026-11-20T12:00:00Z",
                null,
                null);
        assertEquals("[Minecraft Server] **Alex**: Hello", nullServer);
    }

    @Test
    void preventsRecursiveTemplateInjectionWithServerAndPrefix() {
        // User message containing {server} and {prefix} must not be re-expanded
        String formatted = RelayMessageFormatter.formatForDiscord(
                "**{player}**: {message}",
                "Alex",
                "Check out {server} and {prefix} and {player}",
                "2026-11-20T12:00:00Z",
                "SMP",
                "[VIP] ");
        assertEquals("**Alex**: Check out {server} and {prefix} and {player}", formatted);

        // Player name containing placeholders must not inject
        String maliciousPlayer = RelayMessageFormatter.formatForDiscord(
                "[{server}] {player}: {message}",
                "{server}",
                "test",
                "2026-11-20T12:00:00Z",
                "SMP",
                "");
        assertEquals("[SMP] {server}: test", maliciousPlayer);
    }
<<<<<<< HEAD
=======

    @Test
    void formatsSuffixNicknameAndWorldPlaceholdersInDiscord() {
        String formatted = RelayMessageFormatter.formatForDiscord(
                "[{world_alias}] {prefix}{nickname}{suffix}: {message}",
                "AlexReal",
                "AlexNick",
                "Hello world!",
                "2026-11-20T12:00:00Z",
                "SMP",
                "[Admin] ",
                " [VIP]",
                "world_nether",
                "Nether Realm");

        assertEquals("[Nether Realm] \\[Admin\\] AlexNick \\[VIP\\]: Hello world!", formatted);
    }

    @Test
    void formatsEmptySuffixAndNicknameFallbacksCleanlyWithoutExtraSpaces() {
        String formatted = RelayMessageFormatter.formatForDiscord(
                "{prefix}{nickname}{suffix} ({player}): {message}",
                "AlexReal",
                "",
                "No extras",
                "2026-11-20T12:00:00Z",
                "SMP",
                "",
                "",
                "world",
                "world");

        assertEquals("AlexReal (AlexReal): No extras", formatted);
    }

    @Test
    void formatsWebhookUsernameWithNicknameSuffixAndWorld() {
        String username = RelayMessageFormatter.formatWebhookUsername(
                "{prefix}{nickname}{suffix}",
                "AlexReal",
                "AlexNick",
                "SMP",
                "[VIP] ",
                " [Champion]",
                "world",
                "Overworld");

        assertEquals("[VIP] AlexNick [Champion]", username);

        // When nickname, prefix, suffix are empty
        String emptyUsername = RelayMessageFormatter.formatWebhookUsername(
                "{prefix}{nickname}{suffix}",
                "AlexReal",
                "",
                "SMP",
                "",
                "",
                "world",
                "Overworld");

        assertEquals("AlexReal", emptyUsername);
    }

    @Test
    void formatsMinecraftRelayWithExtendedPlaceholders() {
        String minecraft = RelayMessageFormatter.formatForMinecraft(
                "[{server}] {prefix}{player}{suffix}: {message}",
                "AlexReal",
                "AlexDisplay",
                "alex_discord",
                "Greetings",
                "2026-11-20T12:00:00Z",
                "SMP",
                "[Discord] ",
                " [Verified]");

        assertEquals("[SMP] [Discord] AlexReal [Verified]: Greetings", minecraft);
    }

    @Test
    void formatsDiscordWithUuidAndFormattingTranslation() {
        String template = "{player} ({uuid}): {message}";
        String formatted = RelayMessageFormatter.formatForDiscord(
                template,
                "AlexReal",
                "AlexReal",
                "&lBold Message",
                "2026-11-20T12:00:00Z",
                "SMP",
                "",
                "",
                "world",
                "Overworld",
                "069a79f4-44e9-4726-a5be-fca90e38aaf5",
                MinecraftToDiscordFormatter.Options.DEFAULT);

        assertEquals("AlexReal (069a79f4-44e9-4726-a5be-fca90e38aaf5): **Bold Message**", formatted);
    }

    @Test
    void formatsMinecraftWithChannelNicknameAndMarkdownTranslation() {
        String template = "[#{channel}] {nickname}: {message}";
        String formatted = RelayMessageFormatter.formatForMinecraft(
                template,
                "Effective",
                "Display",
                "Username",
                "CustomNick",
                "Hello **world** from discord!",
                "2026-11-20T12:00:00Z",
                "SMP",
                "",
                "",
                "general-chat",
                DiscordToMinecraftFormatter.Options.DEFAULT);

        assertEquals("[#general-chat] CustomNick: Hello §lworld§r from discord!", formatted);
    }
>>>>>>> origin/main
}
