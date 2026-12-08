package com.minebridge.core.command.component;

import com.minebridge.api.component.ButtonInteractionHandler;
import com.minebridge.api.component.ComponentRouteMatch;
import com.minebridge.api.component.ModalSubmitHandler;
import com.minebridge.api.component.SelectMenuInteractionHandler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Lock-free immutable-snapshot router for extension-owned button, select-menu, and modal
 * routes, resolving exact matches before longest-prefix matches.
 */
public final class ComponentRouter {

    public enum ComponentKind {
        BUTTON,
        SELECT_MENU,
        MODAL
    }

    public record ResolvedRoute<H>(
            String extensionId,
            long generation,
            String matchedRoute,
            H handler) {
    }

    public record ExtensionRoutes(
            long generation,
            Map<String, ButtonInteractionHandler> exactButtons,
            List<PrefixEntry<ButtonInteractionHandler>> prefixButtons,
            Map<String, SelectMenuInteractionHandler> exactSelects,
            List<PrefixEntry<SelectMenuInteractionHandler>> prefixSelects,
            Map<String, ModalSubmitHandler> exactModals,
            List<PrefixEntry<ModalSubmitHandler>> prefixModals) {
    }

    public record PrefixEntry<H>(String prefix, H handler) {
    }

    private volatile Map<String, ExtensionRoutes> routesByExtension = Map.of();

    public void publishSnapshot(Map<String, ExtensionRoutes> nextRoutes) {
        Objects.requireNonNull(nextRoutes, "nextRoutes must not be null");
        this.routesByExtension = Map.copyOf(new HashMap<>(nextRoutes));
    }

    public void clear() {
        this.routesByExtension = Map.of();
    }

    public Optional<ResolvedRoute<ButtonInteractionHandler>> resolveButton(String extensionId, String localId) {
        ExtensionRoutes ext = lookup(extensionId, localId);
        if (ext == null) {
            return Optional.empty();
        }
        return resolve(extensionId, ext.generation(), localId, ext.exactButtons(), ext.prefixButtons());
    }

    public Optional<ResolvedRoute<SelectMenuInteractionHandler>> resolveSelectMenu(String extensionId, String localId) {
        ExtensionRoutes ext = lookup(extensionId, localId);
        if (ext == null) {
            return Optional.empty();
        }
        return resolve(extensionId, ext.generation(), localId, ext.exactSelects(), ext.prefixSelects());
    }

    public Optional<ResolvedRoute<ModalSubmitHandler>> resolveModal(String extensionId, String localId) {
        ExtensionRoutes ext = lookup(extensionId, localId);
        if (ext == null) {
            return Optional.empty();
        }
        return resolve(extensionId, ext.generation(), localId, ext.exactModals(), ext.prefixModals());
    }

    private ExtensionRoutes lookup(String extensionId, String localId) {
        if (extensionId == null || localId == null) {
            return null;
        }
        return routesByExtension.get(extensionId);
    }

    private static <H> Optional<ResolvedRoute<H>> resolve(
            String extensionId,
            long generation,
            String localId,
            Map<String, H> exact,
            List<PrefixEntry<H>> prefixes) {
        H exactHandler = exact.get(localId);
        if (exactHandler != null) {
            return Optional.of(new ResolvedRoute<>(extensionId, generation, localId, exactHandler));
        }
        for (PrefixEntry<H> entry : prefixes) {
            if (localId.startsWith(entry.prefix())) {
                return Optional.of(new ResolvedRoute<>(
                        extensionId, generation, entry.prefix(), entry.handler()));
            }
        }
        return Optional.empty();
    }

    public static <H> List<PrefixEntry<H>> sortPrefixesDescending(Map<String, H> rawPrefixes) {
        List<PrefixEntry<H>> list = new ArrayList<>(rawPrefixes.size());
        for (Map.Entry<String, H> entry : rawPrefixes.entrySet()) {
            list.add(new PrefixEntry<>(entry.getKey(), entry.getValue()));
        }
        list.sort(Comparator.<PrefixEntry<H>>comparingInt(e -> e.prefix().length()).reversed()
                .thenComparing(PrefixEntry::prefix));
        return List.copyOf(list);
    }
}
