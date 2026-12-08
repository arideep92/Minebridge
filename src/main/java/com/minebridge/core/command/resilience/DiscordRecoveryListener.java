package com.minebridge.core.command.resilience;

import com.minebridge.core.command.sync.ScopeSyncCoordinator;
import net.dv8tion.jda.api.events.guild.GuildAvailableEvent;
import net.dv8tion.jda.api.events.guild.GuildJoinEvent;
import net.dv8tion.jda.api.events.guild.GuildUnavailableEvent;
import net.dv8tion.jda.api.events.session.SessionRecreateEvent;
import net.dv8tion.jda.api.events.session.SessionResumeEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;

import java.util.Objects;

/**
 * JDA listener driving Discord gateway and guild-availability recovery transitions
 * in {@link ScopeSyncCoordinator}.
 */
public final class DiscordRecoveryListener extends ListenerAdapter {

    private final ScopeSyncCoordinator syncCoordinator;

    public DiscordRecoveryListener(ScopeSyncCoordinator syncCoordinator) {
        this.syncCoordinator = Objects.requireNonNull(syncCoordinator, "syncCoordinator must not be null");
    }

    @Override
    public void onSessionResume(SessionResumeEvent event) {
        // Preserve existing lastSuccessfulSnapshot and dirty/retry schedules; no unnecessary full sync.
    }

    @Override
    public void onSessionRecreate(SessionRecreateEvent event) {
        syncCoordinator.reconcileAfterSessionRecreate();
    }

    @Override
    public void onGuildUnavailable(GuildUnavailableEvent event) {
        syncCoordinator.markGuildUnavailable(event.getGuild().getIdLong());
    }

    @Override
    public void onGuildAvailable(GuildAvailableEvent event) {
        syncCoordinator.markGuildAvailable(event.getGuild().getIdLong());
    }

    @Override
    public void onGuildJoin(GuildJoinEvent event) {
        syncCoordinator.markGuildAvailable(event.getGuild().getIdLong());
    }
}
