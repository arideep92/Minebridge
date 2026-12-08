package com.minebridge.core.command.component;

import com.minebridge.api.component.ButtonInteractionHandler;
import com.minebridge.api.component.ComponentRegistrar;
import com.minebridge.api.component.ComponentRouteMatch;
import com.minebridge.api.component.ModalSubmitHandler;
import com.minebridge.api.component.SelectMenuInteractionHandler;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComponentRegistryAndRoutingTest {

    @Test
    void wireIdCodecValidatesNamespaceLengthAndRejectsMalformedIds() {
        String encoded = ComponentWireIdCodec.encode("my-ext", "ticket:close:42");
        assertEquals("mb:my-ext:ticket:close:42", encoded);

        ComponentWireIdCodec.ParsedWireId parsed = ComponentWireIdCodec.parse(encoded).orElseThrow();
        assertEquals("my-ext", parsed.extensionId());
        assertEquals("ticket:close:42", parsed.localId());

        // Exact 100-char boundary: "mb:" (3) + "a" (1) + ":" (1) + 95 chars = 100
        String maxFor1 = ComponentWireIdCodec.encode("a", "x".repeat(95));
        assertEquals(100, maxFor1.length());
        assertThrows(IllegalArgumentException.class, () -> ComponentWireIdCodec.encode("a", "x".repeat(96)));

        // Longer extensionId reduces localId budget
        String ext10 = "abcdefghij";
        assertEquals(100, ComponentWireIdCodec.encode(ext10, "x".repeat(86)).length());
        assertThrows(IllegalArgumentException.class, () -> ComponentWireIdCodec.encode(ext10, "x".repeat(87)));

        // Malformed wire IDs return empty
        assertTrue(ComponentWireIdCodec.parse(null).isEmpty());
        assertTrue(ComponentWireIdCodec.parse("other:ext:id").isEmpty());
        assertTrue(ComponentWireIdCodec.parse("mb::id").isEmpty());
        assertTrue(ComponentWireIdCodec.parse("mb:ext:").isEmpty());
        assertTrue(ComponentWireIdCodec.parse("mb:BadExt:id").isEmpty());
        assertTrue(ComponentWireIdCodec.parse("mb:ext:mb:nested").isEmpty());
    }

    @Test
    void exactTakesPrecedenceOverLongestPrefixAndExtensionsAreIsolated() {
        ComponentRouter router = new ComponentRouter();
        CoreComponentRegistry registry = new CoreComponentRegistry(router);
        ComponentRegistrar extA = registry.createRegistrar("ext-a");
        ComponentRegistrar extB = registry.createRegistrar("ext-b");

        ButtonInteractionHandler exactBtn = ctx -> CompletableFuture.completedFuture(null);
        ButtonInteractionHandler shortPrefixBtn = ctx -> CompletableFuture.completedFuture(null);
        ButtonInteractionHandler longPrefixBtn = ctx -> CompletableFuture.completedFuture(null);
        SelectMenuInteractionHandler selectA = ctx -> CompletableFuture.completedFuture(null);
        ModalSubmitHandler modalB = ctx -> CompletableFuture.completedFuture(null);

        registry.beginEnable("ext-a", 2L);
        extA.registerButton("ticket:close", ComponentRouteMatch.EXACT, exactBtn);
        extA.registerButton("ticket:", ComponentRouteMatch.PREFIX, shortPrefixBtn);
        extA.registerButton("ticket:close:", ComponentRouteMatch.PREFIX, longPrefixBtn);
        extA.registerSelectMenu("role:", ComponentRouteMatch.PREFIX, selectA);
        registry.commitEnable("ext-a");

        registry.beginEnable("ext-b", 2L);
        extB.registerModal("feedback", ComponentRouteMatch.EXACT, modalB);
        registry.commitEnable("ext-b");

        // Exact > longest prefix > shorter prefix
        ComponentRouter.ResolvedRoute<ButtonInteractionHandler> exact =
                router.resolveButton("ext-a", "ticket:close").orElseThrow();
        assertSame(exactBtn, exact.handler());
        assertEquals("ticket:close", exact.matchedRoute());

        ComponentRouter.ResolvedRoute<ButtonInteractionHandler> longPrefix =
                router.resolveButton("ext-a", "ticket:close:99").orElseThrow();
        assertSame(longPrefixBtn, longPrefix.handler());
        assertEquals("ticket:close:", longPrefix.matchedRoute());

        ComponentRouter.ResolvedRoute<ButtonInteractionHandler> shortPrefix =
                router.resolveButton("ext-a", "ticket:open:1").orElseThrow();
        assertSame(shortPrefixBtn, shortPrefix.handler());

        // Cross-extension isolation
        assertTrue(router.resolveButton("ext-b", "ticket:close").isEmpty());
        assertTrue(router.resolveModal("ext-a", "feedback").isEmpty());
        assertSame(modalB, router.resolveModal("ext-b", "feedback").orElseThrow().handler());
    }

    @Test
    void enforcesDuplicatesRouteCapEnableRollbackReloadRollbackDisableAndShutdown() {
        ComponentRouter router = new ComponentRouter();
        CoreComponentRegistry registry = new CoreComponentRegistry(router, 2);
        ComponentRegistrar extA = registry.createRegistrar("ext-a");

        ButtonInteractionHandler h1 = ctx -> CompletableFuture.completedFuture(null);
        ButtonInteractionHandler h2 = ctx -> CompletableFuture.completedFuture(null);
        ButtonInteractionHandler h3 = ctx -> CompletableFuture.completedFuture(null);

        // Failed enable leaves no partial routes
        registry.beginEnable("ext-a", 2L);
        extA.registerButton("b1", ComponentRouteMatch.EXACT, h1);
        registry.rollbackEnable("ext-a");
        assertTrue(router.resolveButton("ext-a", "b1").isEmpty());

        // Duplicate & route cap enforced
        registry.beginEnable("ext-a", 3L);
        extA.registerButton("b1", ComponentRouteMatch.EXACT, h1);
        assertThrows(IllegalArgumentException.class,
                () -> extA.registerButton("b1", ComponentRouteMatch.EXACT, h2));
        extA.registerButton("b2", ComponentRouteMatch.EXACT, h2);
        assertThrows(IllegalStateException.class,
                () -> extA.registerButton("b3", ComponentRouteMatch.EXACT, h3));
        registry.commitEnable("ext-a");

        // Failed reload preserves prior committed snapshot
        registry.beginReload("ext-a", 4L);
        extA.registerButton("b3", ComponentRouteMatch.EXACT, h3);
        registry.rollbackReload("ext-a");
        assertSame(h1, router.resolveButton("ext-a", "b1").orElseThrow().handler());
        assertTrue(router.resolveButton("ext-a", "b3").isEmpty());

        // Successful reload atomically replaces old handlers
        registry.beginReload("ext-a", 5L);
        extA.registerButton("b3", ComponentRouteMatch.EXACT, h3);
        registry.commitReload("ext-a");
        assertTrue(router.resolveButton("ext-a", "b1").isEmpty());
        assertSame(h3, router.resolveButton("ext-a", "b3").orElseThrow().handler());
        assertEquals(5L, router.resolveButton("ext-a", "b3").orElseThrow().generation());

        // Disable & shutdown reject further mutations and clear routes
        registry.disableExtension("ext-a");
        assertTrue(router.resolveButton("ext-a", "b3").isEmpty());
        assertThrows(IllegalStateException.class,
                () -> extA.registerButton("b4", ComponentRouteMatch.EXACT, h1));

        registry.beginShutdown();
        assertThrows(IllegalStateException.class, () -> registry.beginEnable("ext-a", 6L));
        registry.clearAllOnShutdown();
        assertFalse(router.resolveButton("ext-a", "b3").isPresent());
    }
}
