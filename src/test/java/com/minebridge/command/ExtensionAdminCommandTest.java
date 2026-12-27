package com.minebridge.command;

import com.minebridge.api.ApiVersion;
import com.minebridge.api.IntegrationMode;
import com.minebridge.api.extension.ExtensionDescriptor;
import com.minebridge.api.extension.MineBridgeExtension;
import com.minebridge.api.extension.MineBridgeExtensionContext;
import com.minebridge.core.command.CommandSubsystem;
import com.minebridge.core.command.sync.SyncOutcome;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionAdminCommandTest {

    @TempDir
    Path tempDir;

    @Test
    void enforcesAdminPermissionAndRejectsNonAdminTabComplete() {
        CommandSubsystem subsystem = newSubsystem();
        subsystem.enableExtensions();

        MineBridgeCommand cmd = new MineBridgeCommand(
                null, null, subsystem.getLifecycleController(), Runnable::run);

        List<String> userMessages = new ArrayList<>();
        CommandSender nonAdmin = senderProxy(false, userMessages, new AtomicReference<>());

        cmd.onCommand(nonAdmin, null, "mb", new String[]{"extensions", "list"});
        assertTrue(userMessages.stream().anyMatch(m -> m.contains("Unknown command")));
        assertTrue(cmd.onTabComplete(nonAdmin, null, "mb", new String[]{"extensions", ""}).isEmpty());

        subsystem.shutdown(null);
    }

    @Test
    void executesListInfoDiagnoseReloadDisableCascadeAndTabComplete() throws Exception {
        CommandSubsystem subsystem = newSubsystem();
        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("core-ext")
                        .name("CoreExt")
                        .version("1.0.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .build(),
                noopExt(),
                Set.of());
        subsystem.getBootstrap().register(
                ExtensionDescriptor.builder()
                        .id("addon-ext")
                        .name("AddonExt")
                        .version("1.1.0")
                        .minimumApiVersion(new ApiVersion(1, 1, 0))
                        .requiredDependency("core-ext")
                        .build(),
                noopExt(),
                Set.of());
        subsystem.enableExtensions();

        MineBridgeCommand cmd = new MineBridgeCommand(
                null, null, subsystem.getLifecycleController(), Runnable::run);
        List<String> messages = new ArrayList<>();
        AtomicReference<CountDownLatch> messageLatch = new AtomicReference<>();
        CommandSender admin = senderProxy(true, messages, messageLatch);

        cmd.onCommand(admin, null, "mb", new String[]{"extensions", "list"});
        assertTrue(messages.stream().anyMatch(m -> m.contains("core-ext")));
        assertTrue(messages.stream().anyMatch(m -> m.contains("addon-ext")));

        messages.clear();
        cmd.onCommand(admin, null, "mb", new String[]{"extensions", "info", "missing-id"});
        assertTrue(messages.stream().anyMatch(m -> m.contains("Unknown extension 'missing-id'")));

        messages.clear();
        cmd.onCommand(admin, null, "mb", new String[]{"extensions", "disable", "core-ext", "--bogus"});
        assertTrue(messages.stream().anyMatch(m -> m.contains("Usage:")));

        messages.clear();
        CountDownLatch blockedLatch = new CountDownLatch(1);
        messageLatch.set(blockedLatch);
        cmd.onCommand(admin, null, "mb", new String[]{"extensions", "disable", "core-ext"});
        assertTrue(blockedLatch.await(2, TimeUnit.SECONDS));
        assertTrue(messages.stream().anyMatch(m -> m.contains("Cannot disable 'core-ext'")));
        assertTrue(messages.stream().anyMatch(m -> m.contains("addon-ext")));

        messages.clear();
        CountDownLatch cascadeLatch = new CountDownLatch(1);
        messageLatch.set(cascadeLatch);
        cmd.onCommand(admin, null, "mb", new String[]{"extensions", "disable", "core-ext", "--cascade"});
        assertTrue(cascadeLatch.await(2, TimeUnit.SECONDS));
        assertTrue(messages.stream().anyMatch(m -> m.contains("Disabled extensions in dependency order")));

        messages.clear();
        cmd.onCommand(admin, null, "mb", new String[]{"extensions", "diagnose", "core-ext"});
        assertTrue(messages.stream().anyMatch(m -> m.contains("Diagnostics for")));
        assertTrue(messages.stream().anyMatch(m -> m.contains("DISABLED")));

        assertEquals(List.of("list", "info", "enable", "disable", "reload", "diagnose", "core-ext", "addon-ext"),
                cmd.onTabComplete(admin, null, "mb", new String[]{"extensions", ""}));
        assertEquals(List.of("list", "info", "enable", "disable", "reload", "diagnose", "core-ext", "addon-ext"),
                cmd.onTabComplete(admin, null, "mb", new String[]{"ext", ""}));

        // Short form: /mb ext and /mb ext <id>
        messages.clear();
        cmd.onCommand(admin, null, "mb", new String[]{"ext"});
        assertTrue(messages.stream().anyMatch(m -> m.contains("core-ext")));

        messages.clear();
        cmd.onCommand(admin, null, "mb", new String[]{"ext", "core-ext"});
        assertTrue(messages.stream().anyMatch(m -> m.contains("CoreExt")));

        // Non-admin rejected for short form too
        List<String> nonAdminMsgs = new ArrayList<>();
        CommandSender nonAdmin = senderProxy(false, nonAdminMsgs, new AtomicReference<>());
        cmd.onCommand(nonAdmin, null, "mb", new String[]{"ext"});
        assertTrue(nonAdminMsgs.stream().anyMatch(m -> m.contains("Unknown command")));
        assertEquals(List.of("core-ext", "addon-ext"),
                cmd.onTabComplete(admin, null, "mb", new String[]{"extensions", "disable", ""}));
        assertEquals(List.of("--cascade"),
                cmd.onTabComplete(admin, null, "mb", new String[]{"extensions", "disable", "core-ext", "--"}));

        subsystem.shutdown(null);
    }

    private CommandSubsystem newSubsystem() {
        return new CommandSubsystem(
                "1.6.0",
                () -> IntegrationMode.BOT,
                tempDir,
                Logger.getLogger("AdminCmdTest"),
                msg -> {},
                msg -> {},
                msg -> {},
                (scope, commands) -> CompletableFuture.completedFuture(SyncOutcome.success()),
                TimeUnit.MILLISECONDS.toNanos(50),
                System::nanoTime);
    }

    private static MineBridgeExtension noopExt() {
        return new MineBridgeExtension() {
            @Override
            public void onExtensionEnable(MineBridgeExtensionContext context) {}

            @Override
            public void onExtensionReload(MineBridgeExtensionContext context) {}

            @Override
            public void onExtensionDisable() {}
        };
    }

    private static CommandSender senderProxy(
            boolean admin,
            List<String> sink,
            AtomicReference<CountDownLatch> latchRef) {
        return (CommandSender) Proxy.newProxyInstance(
                CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "hasPermission" -> {
                            return admin && args != null && args.length == 1
                                    && "minebridge.admin".equals(args[0]);
                        }
                        case "sendMessage" -> {
                            if (args != null && args.length > 0 && args[0] instanceof String s) {
                                sink.add(s);
                            } else if (args != null && args.length > 0 && args[0] instanceof String[] arr) {
                                for (String s : arr) {
                                    sink.add(s);
                                }
                            }
                            CountDownLatch latch = latchRef.get();
                            if (latch != null) {
                                latch.countDown();
                            }
                            return null;
                        }
                        case "getName" -> {
                            return admin ? "CONSOLE" : "Player";
                        }
                        default -> {
                            Class<?> ret = method.getReturnType();
                            if (ret == boolean.class) {
                                return false;
                            }
                            if (ret == int.class) {
                                return 0;
                            }
                            return null;
                        }
                    }
                });
    }
}
