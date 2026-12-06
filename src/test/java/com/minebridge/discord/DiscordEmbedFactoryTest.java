package com.minebridge.discord;

import com.minebridge.achievement.AdvancementCategory;
import com.minebridge.achievement.AdvancementContext;
import com.minebridge.death.DeathCategory;
import com.minebridge.death.DeathContext;
import net.dv8tion.jda.api.entities.MessageEmbed;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordEmbedFactoryTest {

    @Test
    void createsJoinLeaveAndFirstJoinEmbeds() {
        MessageEmbed join = DiscordEmbedFactory.playerJoined(
                "Alex", "Alex joined the Minecraft server.", false,
                DiscordEmbedFactory.DEFAULT_FOOTER);
        assertEquals("PLAYER JOINED", join.getTitle());
        assertNull(join.getAuthor());
        assertEquals("Alex joined the Minecraft server.", join.getDescription());
        assertEquals(DiscordEmbedFactory.JOIN_COLOR, join.getColor().getRGB() & 0xFFFFFF);
        assertNotNull(join.getTimestamp());
        assertEquals(DiscordEmbedFactory.DEFAULT_FOOTER, join.getFooter().getText());
        assertEquals(2, join.getFields().size());
        assertEquals("Alex", join.getFields().get(0).getValue());
        assertEquals("Online", join.getFields().get(1).getValue());

        MessageEmbed leave = DiscordEmbedFactory.playerLeft(
                "Alex", "Alex left the Minecraft server.", DiscordEmbedFactory.DEFAULT_FOOTER);
        assertEquals("PLAYER LEFT", leave.getTitle());
        assertNull(leave.getAuthor());
        assertEquals("Alex left the Minecraft server.", leave.getDescription());
        assertEquals(DiscordEmbedFactory.LEAVE_COLOR, leave.getColor().getRGB() & 0xFFFFFF);
        assertNotNull(leave.getTimestamp());
        assertEquals(DiscordEmbedFactory.DEFAULT_FOOTER, leave.getFooter().getText());
        assertEquals(2, leave.getFields().size());
        assertEquals("Offline", leave.getFields().get(1).getValue());

        MessageEmbed firstJoin = DiscordEmbedFactory.playerJoined(
                "Alex", "Alex joined for the first time!", true,
                DiscordEmbedFactory.DEFAULT_FOOTER);
        assertEquals("WELCOME TO THE SERVER", firstJoin.getTitle());
        assertNull(firstJoin.getAuthor());
        assertEquals(
                DiscordEmbedFactory.FIRST_JOIN_COLOR,
                firstJoin.getColor().getRGB() & 0xFFFFFF);
        assertNotNull(firstJoin.getTimestamp());
        assertEquals(DiscordEmbedFactory.DEFAULT_FOOTER, firstJoin.getFooter().getText());
        assertEquals(2, firstJoin.getFields().size());
    }

    @Test
    void createsAdvancementAndChallengeEmbedsWithTheExpectedDetails() {
        AdvancementContext regular = new AdvancementContext(
                "Aridro", "Stone Age", "Mine stone", AdvancementCategory.STORY, false);
        MessageEmbed regularEmbed = DiscordEmbedFactory.advancement(
                regular, "ADVANCEMENT",
                "Aridro has unlocked Stone Age.", 0,
                DiscordEmbedFactory.DEFAULT_FOOTER);
        assertNull(regularEmbed.getTitle());
        assertEquals("Aridro has made the advancement [Stone Age]", regularEmbed.getAuthor().getName());
        assertTrue(regularEmbed.getFields().isEmpty());
        assertEquals(DiscordEmbedFactory.ADVANCEMENT_COLOR,
                regularEmbed.getColor().getRGB() & 0xFFFFFF);
        assertNull(regularEmbed.getTimestamp());
        assertNull(regularEmbed.getFooter());

        AdvancementContext challenge = new AdvancementContext(
                "Aridro", "Cover Me in Debris", "", AdvancementCategory.NETHER, true);
        MessageEmbed challengeEmbed = DiscordEmbedFactory.advancement(
                "CHALLENGE",
                "Aridro has completed Cover Me in Debris!",
                challenge.player(),
                challenge.title(),
                challenge.category().displayName(),
                challenge.challenge(),
                DiscordEmbedFactory.CHALLENGE_COLOR,
                DiscordEmbedFactory.DEFAULT_FOOTER,
                Instant.now());
        assertNull(challengeEmbed.getTitle());
        assertEquals("Aridro has completed the challenge [Cover Me in Debris]", challengeEmbed.getAuthor().getName());
        assertTrue(challengeEmbed.getFields().isEmpty());
        assertEquals(DiscordEmbedFactory.CHALLENGE_COLOR,
                challengeEmbed.getColor().getRGB() & 0xFFFFFF);
        assertNull(challengeEmbed.getTimestamp());
        assertNull(challengeEmbed.getFooter());
    }

    @Test
    void createsDeathEmbedsAndOmitsMissingKiller() {
        DeathContext pvp = new DeathContext(
                "Alex", "Zombie", "entity attack", DeathCategory.MOB_KILL);
        MessageEmbed pvpEmbed = DiscordEmbedFactory.death(
                "DEATH",
                "Alex was slain by Zombie.",
                pvp,
                DiscordEmbedFactory.DEATH_COLOR,
                DiscordEmbedFactory.DEFAULT_FOOTER);
        assertNull(pvpEmbed.getTitle());
        assertEquals("Alex", pvpEmbed.getAuthor().getName());
        assertEquals("Alex was slain by Zombie.", pvpEmbed.getDescription());
        assertTrue(pvpEmbed.getFields().isEmpty());
        assertEquals(DiscordEmbedFactory.DEATH_COLOR,
                pvpEmbed.getColor().getRGB() & 0xFFFFFF);
        assertNull(pvpEmbed.getTimestamp());
        assertNull(pvpEmbed.getFooter());

        DeathContext environmental = new DeathContext(
                "Alex", "", "fall damage", DeathCategory.FALL);
        MessageEmbed environmentEmbed = DiscordEmbedFactory.death(
                "DEATH", "Alex fell to their death.", environmental,
                DiscordEmbedFactory.DEATH_COLOR, DiscordEmbedFactory.DEFAULT_FOOTER);
        assertNull(environmentEmbed.getTitle());
        assertEquals("Alex", environmentEmbed.getAuthor().getName());
        assertEquals("Alex fell to their death.", environmentEmbed.getDescription());
        assertTrue(environmentEmbed.getFields().isEmpty());
        assertNull(environmentEmbed.getTimestamp());
        assertNull(environmentEmbed.getFooter());
    }

    @Test
    void createsServerOnlineAndOfflineEmbeds() {
        MessageEmbed start = DiscordEmbedFactory.serverStarted("MineBridge", "https://icon.invalid");
        assertNull(start.getTitle());
        assertEquals("MineBridge", start.getAuthor().getName());
        assertEquals("Server is online", start.getDescription());
        assertEquals(DiscordEmbedFactory.SERVER_ONLINE_COLOR, start.getColor().getRGB() & 0xFFFFFF);
        assertNull(start.getTimestamp());
        assertNull(start.getFooter());
        assertTrue(start.getFields().isEmpty());

        MessageEmbed stop = DiscordEmbedFactory.serverStopped("MineBridge", null);
        assertNull(stop.getTitle());
        assertEquals("MineBridge", stop.getAuthor().getName());
        assertEquals("Server is offline", stop.getDescription());
        assertEquals(DiscordEmbedFactory.SERVER_OFFLINE_COLOR, stop.getColor().getRGB() & 0xFFFFFF);
        assertNull(stop.getTimestamp());
        assertNull(stop.getFooter());
        assertTrue(stop.getFields().isEmpty());
    }

    @Test
    void escapesDynamicMarkdownAndBuildsEmbedOnlyMessageWithNoAllowedMentions() {
        MessageEmbed embed = DiscordEmbedFactory.playerJoined(
                "@everyone *Alex*",
                DiscordEmbedFactory.discordText("@everyone *Alex* joined."),
                false,
                DiscordEmbedFactory.DEFAULT_FOOTER);
        assertTrue(embed.getFields().get(0).getValue().contains("@\u200Beveryone"));
        assertTrue(embed.getFields().get(0).getValue().contains("\\*Alex\\*"));

        var data = DiscordEmbedFactory.createMessageData(embed);
        assertEquals("", data.getContent());
        assertEquals(1, data.getEmbeds().size());
        assertTrue(data.getAllowedMentions().isEmpty());
    }

    @Test
    void supportsCustomFooterIconUrlAndGracefullyOmitsWhenBlank() {
        String iconUrl = "https://example.com/server-icon.png";
        MessageEmbed joinWithIcon = DiscordEmbedFactory.playerJoined(
                "Alex", "Alex joined the server.", false,
                "MineBridge", iconUrl);
        assertNotNull(joinWithIcon.getFooter());
        assertEquals("MineBridge", joinWithIcon.getFooter().getText());
        assertEquals(iconUrl, joinWithIcon.getFooter().getIconUrl());

        MessageEmbed leaveWithIcon = DiscordEmbedFactory.playerLeft(
                "Alex", "Alex left the server.", "MineBridge", iconUrl);
        assertNotNull(leaveWithIcon.getFooter());
        assertEquals(iconUrl, leaveWithIcon.getFooter().getIconUrl());

        AdvancementContext adv = new AdvancementContext(
                "Alex", "Getting Wood", "", AdvancementCategory.STORY, false);
        MessageEmbed advWithIcon = DiscordEmbedFactory.advancement(
                adv, "ADVANCEMENT", "desc", 0x123456, "MineBridge", iconUrl);
        assertNotNull(advWithIcon.getFooter());
        assertEquals(iconUrl, advWithIcon.getFooter().getIconUrl());

        DeathContext death = new DeathContext("Alex", "Zombie", "attack", DeathCategory.MOB_KILL);
        MessageEmbed deathWithIcon = DiscordEmbedFactory.death(
                "DEATH", "desc", death, 0x123456, "MineBridge", iconUrl);
        assertNotNull(deathWithIcon.getFooter());
        assertEquals(iconUrl, deathWithIcon.getFooter().getIconUrl());

        // Blank or null icon gracefully omitted
        MessageEmbed joinWithoutIcon = DiscordEmbedFactory.playerJoined(
                "Alex", "desc", false, "MineBridge", "   ");
        assertNotNull(joinWithoutIcon.getFooter());
        assertEquals("MineBridge", joinWithoutIcon.getFooter().getText());
        assertTrue(joinWithoutIcon.getFooter().getIconUrl() == null || joinWithoutIcon.getFooter().getIconUrl().isBlank());
    }
}
