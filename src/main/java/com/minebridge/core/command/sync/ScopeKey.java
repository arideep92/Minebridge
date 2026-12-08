package com.minebridge.core.command.sync;

import com.minebridge.api.command.CommandScope;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Canonical scope identifier for command registration, routing, and synchronization.
 */
public record ScopeKey(boolean isGlobal, long guildId) {

    private static final ScopeKey GLOBAL = new ScopeKey(true, 0L);

    public ScopeKey {
        if (isGlobal && guildId != 0L) {
            throw new IllegalArgumentException("Global ScopeKey must have guildId 0");
        }
        if (!isGlobal && guildId <= 0L) {
            throw new IllegalArgumentException("Guild ScopeKey must have positive guildId, got " + guildId);
        }
    }

    public static ScopeKey global() {
        return GLOBAL;
    }

    public static ScopeKey guild(long guildId) {
        return new ScopeKey(false, guildId);
    }

    public static List<ScopeKey> from(CommandScope scope) {
        Objects.requireNonNull(scope, "scope must not be null");
        if (scope.isGlobal()) {
            return List.of(GLOBAL);
        }
        List<ScopeKey> keys = new ArrayList<>(scope.getGuildIds().size());
        for (Long id : scope.getGuildIds()) {
            keys.add(guild(id));
        }
        return List.copyOf(keys);
    }

    @Override
    public String toString() {
        return isGlobal ? "GLOBAL" : "GUILD(" + Long.toUnsignedString(guildId) + ")";
    }
}
