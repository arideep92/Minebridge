package com.minebridge.core.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeBootstrap;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.resilience.ExtensionDependencyResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionDependencyResolverTest {

    @TempDir
    Path tempDir;

    @Test
    void preservesRegistrationOrderWithoutDependencies() {
        ExtensionDependencyResolver.ResolutionResult result = resolveViaSubsystem(List.of(
                desc("alpha", "1.0.0").build(),
                desc("beta", "1.0.0").build(),
                desc("gamma", "1.0.0").build()
        ));
        assertEquals(List.of("alpha", "beta", "gamma"), ids(result.enableOrder()));
        assertEquals(List.of("gamma", "beta", "alpha"), ids(result.shutdownOrder()));
    }

    @Test
    void resolvesSingleAndDiamondDependenciesDeterministically() {
        List<ExtensionDescriptor> descriptors = List.of(
                desc("app", "1.0.0").requiredDependency("web", ">=1.0.0").requiredDependency("db", ">=1.0.0").build(),
                desc("web", "1.1.0").requiredDependency("core-lib", ">=1.0.0 <2.0.0").build(),
                desc("db", "1.2.0").requiredDependency("core-lib", ">=1.0.0 <2.0.0").build(),
                desc("core-lib", "1.5.0").build()
        );

        ExtensionDependencyResolver.ResolutionResult first = resolveViaSubsystem(descriptors);
        ExtensionDependencyResolver.ResolutionResult second = resolveViaSubsystem(descriptors);

        assertEquals(List.of("core-lib", "web", "db", "app"), ids(first.enableOrder()));
        assertEquals(List.of("app", "db", "web", "core-lib"), ids(first.shutdownOrder()));
        assertEquals(ids(first.enableOrder()), ids(second.enableOrder()));
    }

    @Test
    void rejectsMissingAndIncompatibleRequiredDependenciesAndPropagatesTransitively() {
        ExtensionDependencyResolver.ResolutionResult result = resolveViaSubsystem(List.of(
                desc("old-lib", "0.9.0").build(),
                desc("mid", "1.0.0").requiredDependency("old-lib", ">=1.0.0").build(),
                desc("leaf", "1.0.0").requiredDependency("mid").build(),
                desc("missing-req", "1.0.0").requiredDependency("nonexistent").build(),
                desc("independent", "1.0.0").build()
        ));
        assertEquals(List.of("old-lib", "independent"), ids(result.enableOrder()));

        assertFalse(result.statuses().get("mid").eligibleForEnable());
        assertTrue(result.statuses().get("mid").errors().stream()
                .anyMatch(e -> e.contains("Incompatible required dependency 'old-lib'")));

        assertFalse(result.statuses().get("leaf").eligibleForEnable());
        assertTrue(result.statuses().get("leaf").errors().stream()
                .anyMatch(e -> e.contains("Required dependency 'mid' is unavailable")));

        assertFalse(result.statuses().get("missing-req").eligibleForEnable());
        assertTrue(result.statuses().get("missing-req").errors().stream()
                .anyMatch(e -> e.contains("Missing required dependency 'nonexistent'")));
    }

    @Test
    void allowsMissingAndIncompatibleOptionalDependenciesWithWarnings() {
        ExtensionDependencyResolver.ResolutionResult result = resolveViaSubsystem(List.of(
                desc("economy", "0.5.0").build(),
                desc("shop", "1.0.0")
                        .optionalDependency("economy", ">=1.0.0")
                        .optionalDependency("vault-bridge")
                        .build()
        ));
        assertEquals(List.of("economy", "shop"), ids(result.enableOrder()));

        ExtensionDependencyResolver.ExtensionResolutionStatus shopStatus = result.statuses().get("shop");
        assertTrue(shopStatus.eligibleForEnable());
        assertTrue(shopStatus.errors().isEmpty());
        assertEquals(2, shopStatus.warnings().size());
        assertTrue(shopStatus.warnings().stream().anyMatch(w -> w.contains("Incompatible optional dependency 'economy'")));
        assertTrue(shopStatus.warnings().stream().anyMatch(w -> w.contains("Missing optional dependency 'vault-bridge'")));
    }

    @Test
    void detectsCircularDependenciesWithExactCyclePathAndRejectsDependents() {
        ExtensionDependencyResolver.ResolutionResult result = resolveViaSubsystem(List.of(
                desc("a", "1.0.0").requiredDependency("b").build(),
                desc("b", "1.0.0").requiredDependency("c").build(),
                desc("c", "1.0.0").requiredDependency("a").build(),
                desc("d", "1.0.0").requiredDependency("a").build(),
                desc("ok", "1.0.0").build()
        ));
        assertEquals(List.of("ok"), ids(result.enableOrder()));

        for (String cyclic : List.of("a", "b", "c")) {
            assertFalse(result.statuses().get(cyclic).eligibleForEnable());
            assertTrue(result.statuses().get(cyclic).errors().stream()
                    .anyMatch(e -> e.contains("Circular dependency detected:")
                            && e.contains("a -> b -> c -> a")),
                    "Expected cycle path for " + cyclic + ", got: " + result.statuses().get(cyclic).errors());
        }
        assertFalse(result.statuses().get("d").eligibleForEnable());
        assertTrue(result.statuses().get("d").errors().stream()
                .anyMatch(e -> e.contains("dependency cycle")));
    }

    @Test
    void rejectsApiIncompatibleAndMalformedVersionExtensions() {
        ExtensionDependencyResolver.ResolutionResult result = resolveViaSubsystem(List.of(
                desc("too-new", "1.0.0").minimumApiVersion(new ApiVersion(2, 0, 0)).build(),
                desc("too-old", "1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 0, 0))
                        .maximumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                desc("bad-ver", "not-semver").build(),
                desc("good", "1.0.0").maximumApiVersion(new ApiVersion(1, 3, 0)).build()
        ));
        assertEquals(List.of("good"), ids(result.enableOrder()));
        assertFalse(result.statuses().get("too-new").apiCompatible());
        assertFalse(result.statuses().get("too-old").apiCompatible());
        assertTrue(result.statuses().get("bad-ver").parsedVersion().isEmpty());
        assertTrue(result.statuses().get("good").apiCompatible());
    }

    private ExtensionDependencyResolver.ResolutionResult resolveViaSubsystem(List<ExtensionDescriptor> descriptors) {
        CommandSubsystem subsystem = new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.BOT,
                tempDir,
                Logger.getLogger("ResolverTest"),
                msg -> {},
                msg -> {},
                msg -> {});
        MineBridgeExtension noop = new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {}

            @Override
            public void onExtensionReload(MineBridgeExtensionContext context) {}

            @Override
            public void onExtensionDisable() {}
        };
        try {
            for (ExtensionDescriptor d : descriptors) {
                subsystem.getBootstrap().register(d, noop, Set.of());
            }
            subsystem.enableExtensions();
            return subsystem.getLastResolutionResult();
        } finally {
            subsystem.shutdown(null);
        }
    }

    private static ExtensionDescriptor.Builder desc(String id, String version) {
        return ExtensionDescriptor.builder()
                .id(id)
                .name(id)
                .version(version)
                .minimumApiVersion(new ApiVersion(1, 1, 0));
    }

    private static List<String> ids(List<MineBridgeBootstrap.Registration> regs) {
        return regs.stream().map(r -> r.getDescriptor().getId()).toList();
    }
}
