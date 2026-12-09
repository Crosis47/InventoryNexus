package org.mvplugins.multiverse.inventories;

import com.dumptruckman.minecraft.util.Logging;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.mvplugins.multiverse.inventories.command.MVInvCommandCompletion;
import org.mvplugins.multiverse.inventories.command.MVInvCommandConditions;
import org.mvplugins.multiverse.inventories.command.MVInvCommandContexts;
import org.mvplugins.multiverse.inventories.command.MVInvCommandPermissions;
import org.mvplugins.multiverse.inventories.commands.InventoriesCommand;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.handleshare.WriteOnlyShareHandler;
import org.mvplugins.multiverse.inventories.history.InventoryAdminMenu;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.integration.multiverse.MultiverseIntegration;
import org.mvplugins.multiverse.inventories.integration.vault.VaultIntegration;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.DynamicListenerRegistration;
import org.mvplugins.multiverse.inventories.internal.inject.PluginServiceLocator;
import org.mvplugins.multiverse.inventories.internal.world.location.UnloadedWorldLocation;
import org.mvplugins.multiverse.inventories.listeners.MVInvListener;
import org.mvplugins.multiverse.inventories.profile.PlayerNamesMapper;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.StorageRuntime;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditRunner;
import org.mvplugins.multiverse.inventories.profile.group.GroupPolicyException;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.util.ItemStackConverter;
import org.mvplugins.multiverse.inventories.util.FutureNow;
import org.mvplugins.multiverse.inventories.util.Perm;
import org.mvplugins.multiverse.inventories.util.RespawnLocation;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;

/** InventoryNexus entry point. The Java class name is retained for source compatibility. */
public class MultiverseInventories extends JavaPlugin {

    private PluginServiceLocator serviceLocator;
    private MVCommandManager commandManager;
    private InventoriesDupingPatch dupingPatch;
    private boolean ready;
    private boolean loggingInitialized;
    private boolean ownUnloadedLocationAlias;
    private boolean ownRespawnLocationAlias;
    private StorageRuntime storage;
    private BulkEditRunner bulkEdits;
    private String multiverseStatus = "Unavailable";
    private String placeholderStatus = "Unavailable";
    private String luckPermsStatus = "Unavailable";
    private Consumer<Player> worldGameModeEnforcer;

    @Override
    public void onEnable() {
        if (!checkLegacyInstallation()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        Logging.init(this);
        loggingInitialized = true;
        boolean protectProfiles = true;
        try {
            protectProfiles = StorageRuntime.requiresProfileProtection(this, null);
            Files.createDirectories(getDataFolder().toPath());
            serviceLocator = new PluginServiceLocator(this);
            if (ConfigurationSerialization.getClassByAlias("UnloadedWorldLocation") == null) {
                ConfigurationSerialization.registerClass(UnloadedWorldLocation.class);
                ownUnloadedLocationAlias = true;
            }
            if (ConfigurationSerialization.getClassByAlias("RespawnLocation") == null) {
                ConfigurationSerialization.registerClass(RespawnLocation.class);
                ownRespawnLocationAlias = true;
            }
            ProfileTypes.init(this);
            Sharables.init(this);
            Perm.register(this);
            ItemStackConverter.init(this);
            var config = getService(InventoriesConfig.class);
            config.loadForStartup().get();
            protectProfiles |= StorageRuntime.requiresConfiguredProtection(config.getConfig());
            getService(WorldGroupManager.class).load().get();
            storage = StorageRuntime.start(this, config.getConfig());
            bulkEdits = new BulkEditRunner(this);
            if (config.getFirstRun() && !getServer().getWorlds().isEmpty()) {
                config.setFirstRun(false).get();
            }
            config.save().get();

            commandManager = getService(MVCommandManager.class);
            getService(MVInvCommandCompletion.class);
            getService(MVInvCommandContexts.class);
            getService(MVInvCommandConditions.class);
            getService(MVInvCommandPermissions.class);
            serviceLocator.getAllServices(InventoriesCommand.class).forEach(commandManager::registerCommand);

            getService(PlayerNamesMapper.class).loadMap();
            var registration = getService(DynamicListenerRegistration.class);
            serviceLocator.getAllServices(MVInvListener.class).forEach(listener -> registration.register(listener, this));
            dupingPatch = InventoriesDupingPatch.enableDupingPatch(this);
            MultiverseInventoriesApi.init(this);
            getService(PlayerInventoryCheckpoints.class).start();
            getService(InventoryHistory.class).start();
            ready = true;
            getServer().getScheduler().runTask(this, () -> {
                if (ready) {
                    if (config.getFirstRun() && !getServer().getWorlds().isEmpty()) {
                        config.setFirstRun(false).get();
                        config.save().get();
                    }
                    reportGroupConflicts();
                }
            });
            getLogger().info("Profile storage: " + storage.status());
            registerOptionalIntegrations();
            getLogger().info("Multiverse integration: " + multiverseStatus);
        } catch (Exception | LinkageError error) {
            getLogger().log(Level.SEVERE, "InventoryNexus startup failed", error);
            if (protectProfiles) {
                tearDown();
                denyLoginWhileStorageIsUnavailable();
            } else {
                getServer().getPluginManager().disablePlugin(this);
            }
        }
    }

    private void denyLoginWhileStorageIsUnavailable() {
        String reason = "InventoryNexus profile storage is unavailable. Contact a server administrator.";
        getServer().getPluginManager().registerEvents(new Listener() {
            @EventHandler(priority = EventPriority.MONITOR)
            public void preLogin(AsyncPlayerPreLoginEvent event) {
                if (event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
                    event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, reason);
                }
            }

            @EventHandler
            public void join(PlayerJoinEvent event) {
                event.getPlayer().kickPlayer(reason);
            }
        }, this);
        getServer().getOnlinePlayers().forEach(player -> player.kickPlayer(reason));
        getLogger().severe("Player logins are closed until InventoryNexus storage starts successfully.");
    }

    private boolean checkLegacyInstallation() {
        var predecessors = List.of("PlayerNexus", "Multiverse-Inventories");
        for (String predecessor : predecessors) {
            if (getServer().getPluginManager().getPlugin(predecessor) != null) {
                getLogger().severe(predecessor + " is installed. Remove its JAR before enabling InventoryNexus.");
                return false;
            }
        }
        if (!new File(getDataFolder(), InventoriesConfig.CONFIG_FILENAME).isFile()) {
            for (String predecessor : predecessors) {
                if (new File(getDataFolder().getParentFile(), predecessor).isDirectory()) {
                    getLogger().severe(predecessor + " data was found. Copy and validate your current plugin data in the InventoryNexus folder before enabling it.");
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    public void onDisable() {
        if (!loggingInitialized && serviceLocator == null) {
            return;
        }
        try {
            if (bulkEdits != null) {
                bulkEdits.close();
            }
            if (ready) {
                cleanUp("close the inventory admin menu", () -> getService(InventoryAdminMenu.class).close());
                saveOnlinePlayers();
            }
        } finally {
            tearDown();
        }
    }

    private void tearDown() {
        ready = false;
        if (bulkEdits != null) {
            bulkEdits.close();
        }
        HandlerList.unregisterAll(this);
        getServer().getScheduler().cancelTasks(this);
        MultiverseInventoriesApi.shutdown();
        if (dupingPatch != null) {
            cleanUp("disable the inventory patch", dupingPatch::disable);
            dupingPatch = null;
        }
        if (commandManager != null) {
            cleanUp("unregister commands", commandManager::unregisterCommands);
            commandManager = null;
        }
        if (storage != null) {
            cleanUp("close profile storage", storage::close);
            storage = null;
        }
        if (serviceLocator != null) {
            cleanUp("close plugin services", serviceLocator::close);
            serviceLocator = null;
        }
        if (ownUnloadedLocationAlias) {
            ConfigurationSerialization.unregisterClass(UnloadedWorldLocation.class);
            ownUnloadedLocationAlias = false;
        }
        if (ownRespawnLocationAlias) {
            ConfigurationSerialization.unregisterClass(RespawnLocation.class);
            ownRespawnLocationAlias = false;
        }
        if (loggingInitialized) {
            Logging.shutdown();
            loggingInitialized = false;
        }
    }

    private void cleanUp(String action, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(Level.SEVERE, "Could not " + action, failure);
        }
    }

    private void saveOnlinePlayers() {
        var history = getService(InventoryHistory.class);
        List<CompletableFuture<?>> writes = new ArrayList<>();
        for (Player player : getServer().getOnlinePlayers()) {
            cleanUp("capture shutdown history for " + player.getName(), () -> history.capture(player, HistoryTrigger.SHUTDOWN));
            try {
                writes.add(WriteOnlyShareHandler.saveActiveProfile(this, player).exceptionally(failure -> {
                    getLogger().log(Level.SEVERE, "Could not save " + player.getName() + " during shutdown", failure);
                    return null;
                }));
            } catch (RuntimeException | LinkageError failure) {
                getLogger().log(Level.SEVERE, "Could not start the shutdown save for " + player.getName(), failure);
            }
        }
        cleanUp("drain shutdown saves", () -> FutureNow.get(CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new))));
        cleanUp("drain pending quit saves", () -> FutureNow.get(getService(PlayerInventoryCheckpoints.class).drainQuitSaves()));
    }

    private void registerOptionalIntegrations() {
        var config = getService(InventoriesConfig.class);
        multiverseStatus = activateIntegration("Multiverse-Core", config.isIntegrationEnabled("multiverse"), () -> {
            if (config.getCoordinateMultiverseGameMode()) {
                worldGameModeEnforcer = MultiverseIntegration.worldGameModeEnforcer();
            }
            if (!config.getRegisterMultiverseLastLocation()) {
                return "Enabled without ll: destination";
            }
            MultiverseIntegration.register(this);
            return "Enabled with ll: destination";
        });
        luckPermsStatus = activateIntegration("LuckPerms", config.isIntegrationEnabled("luckperms"), () -> {
            getService(WorldGroupContextCalculator.class);
            return "Enabled";
        });
        placeholderStatus = activateIntegration("PlaceholderAPI",
                config.isIntegrationEnabled("placeholderapi") && config.getRegisterPapiHook(), () -> {
                    if (!getService(PlaceholderExpansionHook.class).register()) {
                        throw new IllegalStateException("Placeholder expansion was rejected");
                    }
                    return "Enabled";
                });
    }

    private String activateIntegration(String dependency, boolean enabled, java.util.function.Supplier<String> activate) {
        if (!enabled) {
            return "Disabled in configuration";
        }
        if (!getServer().getPluginManager().isPluginEnabled(dependency)) {
            return "Unavailable";
        }
        try {
            return activate.get();
        } catch (RuntimeException | LinkageError error) {
            getLogger().log(Level.WARNING, dependency + " integration could not initialize", error);
            return "Initialization failed";
        }
    }

    public String getIntegrationStatus() {
        var config = getService(InventoriesConfig.class);
        String vault = activateIntegration("Vault", config.isIntegrationEnabled("vault"), () ->
                VaultIntegration.hasProvider() ? "Enabled" : "No economy provider");
        return "Multiverse-Core: " + multiverseStatus + " | LuckPerms: " + luckPermsStatus
                + " | PlaceholderAPI: " + placeholderStatus + " | Vault: " + vault;
    }

    public void enforceDestinationGameMode(Player player) {
        if (worldGameModeEnforcer != null) {
            try {
                worldGameModeEnforcer.accept(player);
            } catch (RuntimeException | LinkageError error) {
                worldGameModeEnforcer = null;
                getLogger().log(Level.WARNING, "Multiverse game-mode coordination failed. Using native transitions.", error);
            }
        }
    }

    public PluginServiceLocator getServiceLocator() {
        return serviceLocator;
    }

    public BulkEditRunner getBulkEditRunner() {
        return bulkEdits;
    }

    public StorageRuntime getStorageRuntime() {
        return storage;
    }

    private <T> T getService(Class<T> type) {
        return serviceLocator.getService(type);
    }

    @Override
    public FileConfiguration getConfig() {
        return serviceLocator == null ? super.getConfig() : getService(InventoriesConfig.class).getConfig();
    }

    @Override
    public void reloadConfig() {
        var config = getService(InventoriesConfig.class);
        var previous = config.getConfig().getConfigurationSection("storage");
        var storageSettings = previous == null ? java.util.Map.of() : previous.getValues(true);
        try {
            config.reloadWithGroups();
        } catch (Exception failure) {
            String message = "InventoryNexus reload rejected. " + failure.getMessage();
            getLogger().warning(message);
            throw new GroupPolicyException(message, failure);
        }
        var reloaded = config.getConfig().getConfigurationSection("storage");
        if (reloaded != null && !storageSettings.equals(reloaded.getValues(true))) {
            getLogger().info("Storage configuration is applied after a full server restart.");
        }
        getService(PlayerInventoryCheckpoints.class).reschedule();
        reportGroupConflicts();
    }

    private void reportGroupConflicts() {
        getService(WorldGroupManager.class).checkForConflicts().sendConflictIssue(commandManager.getConsoleCommandIssuer());
    }
}
