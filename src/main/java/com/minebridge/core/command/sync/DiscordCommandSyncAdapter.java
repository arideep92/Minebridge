package com.minebridge.core.command.sync;

import com.minebridge.api.command.SlashCommandDefinition;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Transport boundary for bulk-overwriting Discord application commands for a single {@link ScopeKey}.
 */
public interface DiscordCommandSyncAdapter {

    /**
     * Asynchronously issues a bulk overwrite for {@code scope} with {@code commands}.
     *
     * @param scope the target {@link ScopeKey}
     * @param commands the complete schema-only command list for that scope
     * @return a future completing with the classified {@link SyncOutcome}
     */
    CompletableFuture<SyncOutcome> bulkOverwrite(ScopeKey scope, List<SlashCommandDefinition> commands);
}
