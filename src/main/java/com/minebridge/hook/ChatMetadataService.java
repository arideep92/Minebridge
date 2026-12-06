package com.minebridge.hook;

import com.minebridge.config.ConfigManager;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Unified metadata and chat provider orchestration facade.
 * Manages optional integrations (LuckPerms, Vault, EssentialsX, Multiverse-Core, PlaceholderAPI)
 * with strict provider precedence:
 * - Prefix / Suffix: LuckPerms (native) -> Vault Chat (fallback) -> empty
 * - Nickname / Display: EssentialsX -> Bukkit DisplayName -> Player Name
 * - World Name: Bukkit World Name
 * - World Alias: Multiverse-Core -> Bukkit World Name
 * - Placeholders: PlaceholderAPI (trusted templates only, never user message content)
 *
 * All integrations are strictly optional. Failures in any integration are caught and logged,
 * falling back safely so MineBridge never fails or disables because of a third-party hook.
 */
public class ChatMetadataService {

    private volatile LuckPermsHook luckPerms;
    private volatile VaultHook vault;
    private volatile EssentialsHook essentials;
    private volatile MultiverseHook multiverse;
    private volatile PlaceholderApiHook placeholderApi;
    private final Consumer<String> errorLogger;
    private volatile Supplier<ConfigManager.IntegrationsSettings> integrationsSupplier;

    /**
     * Standard runtime constructor for Bukkit.
     */
    public ChatMetadataService() {
        this((Consumer<String>) null);
    }

    /**
     * Runtime constructor with an error logger.
     */
    public ChatMetadataService(Consumer<String> errorLogger) {
        this((ConfigManager) null, errorLogger);
    }

    /**
     * Config-aware runtime constructor enforcing advanced.yml integrations.*.enabled toggles.
     */
    public ChatMetadataService(ConfigManager config, Consumer<String> errorLogger) {
        this.errorLogger = errorLogger;
        this.integrationsSupplier = config != null
                ? config::integrations
                : ConfigManager.IntegrationsSettings::defaultSettings;
        ConfigManager.IntegrationsSettings initial = currentIntegrations();
        if (initial.luckPerms()) {
            this.luckPerms = initLuckPerms(errorLogger);
        }
        if (initial.vault()) {
            this.vault = initVault(errorLogger);
        }
        if (initial.essentials()) {
            this.essentials = initEssentials(errorLogger);
        }
        if (initial.multiverse()) {
            this.multiverse = initMultiverse(errorLogger);
        }
        if (initial.placeholderApi()) {
            this.placeholderApi = initPlaceholderApi(errorLogger);
        }
    }

    /**
     * Constructor allowing injected hooks for unit tests.
     */
    public ChatMetadataService(
            LuckPermsHook luckPerms,
            VaultHook vault,
            EssentialsHook essentials,
            MultiverseHook multiverse,
            PlaceholderApiHook placeholderApi) {
        this(luckPerms, vault, essentials, multiverse, placeholderApi, null);
    }

    /**
     * Full constructor allowing injected hooks and error logger.
     */
    public ChatMetadataService(
            LuckPermsHook luckPerms,
            VaultHook vault,
            EssentialsHook essentials,
            MultiverseHook multiverse,
            PlaceholderApiHook placeholderApi,
            Consumer<String> errorLogger) {
        this(luckPerms, vault, essentials, multiverse, placeholderApi,
                errorLogger, ConfigManager.IntegrationsSettings::defaultSettings);
    }

    /**
     * Test constructor allowing injected hooks alongside dynamic integration toggles.
     */
    public ChatMetadataService(
            LuckPermsHook luckPerms,
            VaultHook vault,
            EssentialsHook essentials,
            MultiverseHook multiverse,
            PlaceholderApiHook placeholderApi,
            Consumer<String> errorLogger,
            Supplier<ConfigManager.IntegrationsSettings> integrationsSupplier) {
        this.errorLogger = errorLogger;
        this.integrationsSupplier = integrationsSupplier != null
                ? integrationsSupplier
                : ConfigManager.IntegrationsSettings::defaultSettings;
        this.luckPerms = luckPerms != null ? luckPerms : initLuckPerms(errorLogger);
        this.vault = vault != null ? vault : initVault(errorLogger);
        this.essentials = essentials != null ? essentials : initEssentials(errorLogger);
        this.multiverse = multiverse != null ? multiverse : initMultiverse(errorLogger);
        this.placeholderApi = placeholderApi != null ? placeholderApi : initPlaceholderApi(errorLogger);
    }

    private static LuckPermsHook initLuckPerms(Consumer<String> errorLogger) {
        return safeInit("LuckPerms", () -> new LuckPermsHook(errorLogger),
                new LuckPermsHook(() -> false, (p, u) -> "", (p, u) -> ""), errorLogger);
    }

    private static VaultHook initVault(Consumer<String> errorLogger) {
        return safeInit("Vault", () -> new VaultHook(errorLogger),
                new VaultHook(() -> false, (p, w) -> "", (p, w) -> "", p -> ""), errorLogger);
    }

    private static EssentialsHook initEssentials(Consumer<String> errorLogger) {
        return safeInit("EssentialsX", () -> new EssentialsHook(errorLogger),
                new EssentialsHook(() -> false, p -> p != null ? p.getName() : ""), errorLogger);
    }

    private static MultiverseHook initMultiverse(Consumer<String> errorLogger) {
        return safeInit("Multiverse-Core", () -> new MultiverseHook(errorLogger),
                new MultiverseHook(() -> false, w -> w != null ? w.getName() : ""), errorLogger);
    }

    private static PlaceholderApiHook initPlaceholderApi(Consumer<String> errorLogger) {
        return safeInit("PlaceholderAPI", () -> new PlaceholderApiHook(errorLogger),
                new PlaceholderApiHook(() -> false, (p, t) -> t), errorLogger);
    }

    private ConfigManager.IntegrationsSettings currentIntegrations() {
        ConfigManager.IntegrationsSettings settings =
                integrationsSupplier != null ? integrationsSupplier.get() : null;
        return settings != null ? settings : ConfigManager.IntegrationsSettings.defaultSettings();
    }

    private LuckPermsHook activeLuckPerms() {
        if (!currentIntegrations().luckPerms()) {
            return null;
        }
        LuckPermsHook hook = luckPerms;
        if (hook == null) {
            hook = initLuckPerms(errorLogger);
            luckPerms = hook;
        }
        return hook;
    }

    private VaultHook activeVault() {
        if (!currentIntegrations().vault()) {
            return null;
        }
        VaultHook hook = vault;
        if (hook == null) {
            hook = initVault(errorLogger);
            vault = hook;
        }
        return hook;
    }

    private EssentialsHook activeEssentials() {
        if (!currentIntegrations().essentials()) {
            return null;
        }
        EssentialsHook hook = essentials;
        if (hook == null) {
            hook = initEssentials(errorLogger);
            essentials = hook;
        }
        return hook;
    }

    private MultiverseHook activeMultiverse() {
        if (!currentIntegrations().multiverse()) {
            return null;
        }
        MultiverseHook hook = multiverse;
        if (hook == null) {
            hook = initMultiverse(errorLogger);
            multiverse = hook;
        }
        return hook;
    }

    private PlaceholderApiHook activePlaceholderApi() {
        if (!currentIntegrations().placeholderApi()) {
            return null;
        }
        PlaceholderApiHook hook = placeholderApi;
        if (hook == null) {
            hook = initPlaceholderApi(errorLogger);
            placeholderApi = hook;
        }
        return hook;
    }

    private static <T> T safeInit(String name, Supplier<T> supplier, T fallback, Consumer<String> errorLogger) {
        try {
            return supplier.get();
        } catch (Throwable t) {
            HookUtil.checkFatal(t);
            if (errorLogger != null) {
                errorLogger.accept("Failed to initialize optional integration " + name + ": "
                        + t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : ""));
            }
            return fallback;
        }
    }

    private void logHookError(String integration, String action, Throwable t) {
        HookUtil.checkFatal(t);
        if (errorLogger != null) {
            errorLogger.accept("Optional integration " + integration + " failed during " + action + ": "
                    + t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : ""));
        }
    }

    public LuckPermsHook getLuckPermsHook() {
        return luckPerms;
    }

    /**
     * Checks whether LuckPerms integration is currently enabled in configuration and available,
     * initializing the hook lazily if integrations.luckperms.enabled was turned on via reload.
     */
    public boolean isLuckPermsAvailable() {
        try {
            LuckPermsHook hook = activeLuckPerms();
            return hook != null && hook.isAvailable();
        } catch (Throwable t) {
            logHookError("LuckPerms", "isAvailable", t);
            return false;
        }
    }

    public VaultHook getVaultHook() {
        return vault;
    }

    public EssentialsHook getEssentialsHook() {
        return essentials;
    }

    public MultiverseHook getMultiverseHook() {
        return multiverse;
    }

    public PlaceholderApiHook getPlaceholderApiHook() {
        return placeholderApi;
    }

    /**
     * Resolves effective prefix with strict precedence: LuckPerms -> Vault -> empty.
     */
    public String getPrefix(Player player) {
        if (player == null) {
            return "";
        }
        try {
            LuckPermsHook lp = activeLuckPerms();
            if (lp != null && lp.isAvailable()) {
                String lpPrefix = lp.getPrefix(player);
                if (lpPrefix != null && !lpPrefix.isBlank()) {
                    return lpPrefix;
                }
            }
        } catch (Throwable t) {
            logHookError("LuckPerms", "getPrefix", t);
        }
        try {
            VaultHook v = activeVault();
            if (v != null && v.isAvailable()) {
                String vaultPrefix = v.getPrefix(player);
                if (vaultPrefix != null && !vaultPrefix.isBlank()) {
                    return vaultPrefix;
                }
            }
        } catch (Throwable t) {
            logHookError("Vault", "getPrefix", t);
        }
        return "";
    }

    /**
     * Resolves effective suffix with strict precedence: LuckPerms -> Vault -> empty.
     */
    public String getSuffix(Player player) {
        if (player == null) {
            return "";
        }
        try {
            LuckPermsHook lp = activeLuckPerms();
            if (lp != null && lp.isAvailable()) {
                String lpSuffix = lp.getSuffix(player);
                if (lpSuffix != null && !lpSuffix.isBlank()) {
                    return lpSuffix;
                }
            }
        } catch (Throwable t) {
            logHookError("LuckPerms", "getSuffix", t);
        }
        try {
            VaultHook v = activeVault();
            if (v != null && v.isAvailable()) {
                String vaultSuffix = v.getSuffix(player);
                if (vaultSuffix != null && !vaultSuffix.isBlank()) {
                    return vaultSuffix;
                }
            }
        } catch (Throwable t) {
            logHookError("Vault", "getSuffix", t);
        }
        return "";
    }

    /**
     * Resolves player display nickname: EssentialsX -> Bukkit DisplayName -> Real Name.
     */
    public String getNickname(Player player) {
        if (player == null) {
            return "";
        }
        try {
            EssentialsHook ess = activeEssentials();
            if (ess != null && ess.isAvailable()) {
                String nick = ess.getNickname(player);
                if (nick != null && !nick.isBlank()) {
                    return nick;
                }
            }
        } catch (Throwable t) {
            logHookError("EssentialsX", "getNickname", t);
        }
        try {
            String displayName = player.getDisplayName();
            if (displayName != null && !displayName.isBlank()) {
                return displayName;
            }
        } catch (Throwable ignored) {
            HookUtil.checkFatal(ignored);
        }
        try {
            return player.getName() != null ? player.getName() : "";
        } catch (Throwable ignored) {
            HookUtil.checkFatal(ignored);
            return "";
        }
    }

    /**
     * Resolves player's current world name.
     */
    public String getWorldName(Player player) {
        if (player == null) {
            return "";
        }
        try {
            if (player.getWorld() != null && player.getWorld().getName() != null) {
                return player.getWorld().getName();
            }
        } catch (Throwable ignored) {
            HookUtil.checkFatal(ignored);
        }
        return "";
    }

    /**
     * Resolves player's current world alias: Multiverse-Core -> Bukkit World Name.
     */
    public String getWorldAlias(Player player) {
        if (player == null) {
            return "";
        }
        World world = null;
        try {
            world = player.getWorld();
        } catch (Throwable ignored) {
            HookUtil.checkFatal(ignored);
        }
        if (world == null) {
            return "";
        }
        try {
            MultiverseHook mv = activeMultiverse();
            if (mv != null && mv.isAvailable()) {
                String alias = mv.getWorldAlias(world);
                if (alias != null && !alias.isBlank()) {
                    return alias;
                }
            }
        } catch (Throwable t) {
            logHookError("Multiverse-Core", "getWorldAlias", t);
        }
        try {
            return world.getName() != null ? world.getName() : "";
        } catch (Throwable ignored) {
            HookUtil.checkFatal(ignored);
            return "";
        }
    }

    /**
     * Applies PlaceholderAPI on trusted server templates. Never on user chat messages.
     */
    public String applyPlaceholders(Player player, String template) {
        if (template == null || template.isEmpty()) {
            return "";
        }
        try {
            PlaceholderApiHook papi = activePlaceholderApi();
            if (papi != null) {
                return papi.applyPlaceholders(player, template);
            }
        } catch (Throwable t) {
            logHookError("PlaceholderAPI", "applyPlaceholders", t);
        }
        return template;
    }
}
