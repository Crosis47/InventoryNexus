package org.mvplugins.multiverse.inventories.listeners;

import com.dumptruckman.minecraft.util.Logging;
import com.google.common.base.Strings;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.annotations.DefaultEventPriority;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.annotations.EventMethod;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.annotations.IgnoreIfCancelled;
import io.vavr.control.Try;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.handleshare.GameModeShareHandler;
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership;
import org.mvplugins.multiverse.inventories.handleshare.ProfileLoadException;
import org.mvplugins.multiverse.inventories.handleshare.ReadOnlyShareHandler;
import org.mvplugins.multiverse.inventories.handleshare.SingleShareWriter;
import org.mvplugins.multiverse.inventories.handleshare.WorldChangeShareHandler;
import org.mvplugins.multiverse.inventories.handleshare.WriteOnlyShareHandler;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.PlayerNamesMapper;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStoreProvider;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.GlobalProfile;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.inventory.InventoryHolder;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.util.FutureNow;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Level;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Events related to handling of player profile changes.
 */
@Service
final class ShareHandleListener implements MVInvListener {

    private final MultiverseInventories inventories;
    private final InventoriesConfig config;
    private final WorldGroupManager worldGroupManager;
    private final ProfileDataSource profileDataSource;
    private final ProfileContainerStoreProvider profileContainerStoreProvider;
    private final ProfileOwnership ownership;
    private final PlayerInventoryCheckpoints checkpoints;
    private final InventoryHistory history;
    private final Map<UUID, WorldAndMode> currentProfiles = new HashMap<>();
    private final Set<UUID> failedLoads = new HashSet<>();
    private static final String LOAD_FAILED = "InventoryNexus could not load your profile. Contact a server administrator.";


    private record WorldAndMode(String world, GameMode mode) {
    }

    @Inject
    ShareHandleListener(
            @NotNull MultiverseInventories inventories, InventoriesConfig config,
            @NotNull WorldGroupManager worldGroupManager,
            @NotNull ProfileDataSource profileDataSource,
            @NotNull ProfileContainerStoreProvider profileContainerStoreProvider,
            @NotNull ProfileOwnership ownership,
            @NotNull PlayerInventoryCheckpoints checkpoints,
            @NotNull InventoryHistory history) {
        this.inventories = inventories;
        this.config = config;
        this.worldGroupManager = worldGroupManager;
        this.profileDataSource = profileDataSource;
        this.profileContainerStoreProvider = profileContainerStoreProvider;
        this.ownership = ownership;
        this.checkpoints = checkpoints;
        this.history = history;
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != Result.ALLOWED) {
            return;
        }
        Logging.finer("Loading global profile for Player{name:'%s', uuid:'%s'}.",
                event.getName(), event.getUniqueId());
        try {
            inventories.getStorageRuntime().checkLogin(event.getUniqueId());
            verifyCorrectPlayerName(event.getUniqueId(), event.getName());
        } catch (RuntimeException failure) {
            inventories.getLogger().log(Level.SEVERE, "Could not verify the profile for " + event.getName(), failure);
            event.disallow(Result.KICK_OTHER, LOAD_FAILED);
            return;
        }

        long startTime = System.nanoTime();
        List<CompletableFuture<PlayerProfile>> profileFutures = new ArrayList<>();
        config.getPreloadDataOnJoinWorlds().forEach(worldName -> profileFutures.add(profileDataSource.getPlayerProfile(
                ProfileKey.of(ContainerType.WORLD, worldName, ProfileTypes.SURVIVAL, event.getUniqueId(), event.getName()))));
        config.getPreloadDataOnJoinGroups().forEach(groupName -> profileFutures.add(profileDataSource.getPlayerProfile(
                ProfileKey.of(ContainerType.GROUP, groupName, ProfileTypes.SURVIVAL, event.getUniqueId(), event.getName()))));
        Try.run(() -> CompletableFuture.allOf(profileFutures.toArray(new CompletableFuture[0])).get(10, TimeUnit.SECONDS))
                .onSuccess(ignore -> Logging.finer("Preloaded data for Player{name:'%s', uuid:'%s'}. Time taken: %4.4f ms",
                        event.getName(), event.getUniqueId(), (System.nanoTime() - startTime) / 1000000.0))
                .onFailure(e -> Logging.warning("Preload data errored out: %s", e.getMessage()));
    }

    /**
     * Called when a player joins the server.
     *
     * @param event The player join event.
     */
    @EventMethod
    void playerJoin(final PlayerJoinEvent event) {
        final Player player = event.getPlayer();
        currentProfiles.put(player.getUniqueId(), new WorldAndMode(player.getWorld().getName(), player.getGameMode()));
        try {
            inventories.getStorageRuntime().checkHealthy();
            // The name can change between pre-login and join.
            verifyCorrectPlayerName(player.getUniqueId(), player.getName());
            GlobalProfile globalProfile = FutureNow.get(profileDataSource.getGlobalProfile(GlobalProfileKey.of(player)));
            if (globalProfile.shouldLoadOnLogin()) {
                new ReadOnlyShareHandler(inventories, player).handleSharing();
            } else {
                var owner = checkpoints.savedOwner(player);
                if (owner.isPresent()) {
                    reconcileSavedOwner(player, owner.get());
                } else {
                    verifyCorrectWorld(player, player.getWorld().getName(), globalProfile);
                }
            }
            globalProfile.setLastKnownName(player.getName());
            globalProfile.setLoadOnLogin(false);
            globalProfile.setLastWorld(player.getWorld().getName());
            reportWrite(profileDataSource.updateGlobalProfile(globalProfile), player.getName());
            checkpoints.profileApplied(player, player.getWorld().getName(), player.getGameMode());
            history.joined(player);
        } catch (RuntimeException failure) {
            disconnectAfterReadFailure(player, failure);
        }
    }

    private void verifyCorrectPlayerName(UUID uuid, String name) {
        PlayerNamesMapper.getInstance().checkAvailable(uuid, name);
        FutureNow.get(profileDataSource.getExistingGlobalProfile(GlobalProfileKey.of(uuid, name))).peek(globalProfile -> {
            String previous = globalProfile.getLastKnownName();
            if (previous.isBlank() || previous.equals(name)) {
                return;
            }
            Logging.info("Player %s changed name from '%s' to '%s'. Migrating profile storage.", uuid, previous, name);
            try {
                profileDataSource.migratePlayerProfileName(previous, name);
            } catch (IOException error) {
                throw new java.io.UncheckedIOException("Could not migrate player profiles", error);
            }
            globalProfile.setLastKnownName(name).get();
            FutureNow.get(profileDataSource.updateGlobalProfile(globalProfile));
        });
    }

    private void disconnectAfterReadFailure(Player player, RuntimeException failure) {
        inventories.getLogger().log(Level.SEVERE, "Profile transition stopped for " + player.getName(), failure);
        failedLoads.add(player.getUniqueId());
        player.kickPlayer(LOAD_FAILED);
    }

    private void reportWrite(CompletableFuture<Void> write, String playerName) {
        write.whenComplete((ignored, failure) -> {
            if (failure != null) {
                inventories.getLogger().log(Level.SEVERE, "Could not persist the profile for " + playerName, failure);
            }
        });
    }

    /**
     * Called when a player leaves the server.
     *
     * @param event The player quit event.
     */
    @EventMethod
    void playerQuit(final PlayerQuitEvent event) {
        final Player player = event.getPlayer();
        final String world = player.getWorld().getName();
        currentProfiles.remove(player.getUniqueId());
        checkpoints.forget(player);

        if (failedLoads.remove(player.getUniqueId())) {
            history.left(player);
            return;
        }

        history.capture(player, HistoryTrigger.DISCONNECT);
        history.left(player);

        // Record where the player left before capturing and persisting the active profile.
        FutureNow.get(SingleShareWriter.of(inventories, player, Sharables.LAST_LOCATION)
                .write(player.getLocation().clone(), false));
        reportWrite(new WriteOnlyShareHandler(inventories, player).handleSharing(), player.getName());
        reportWrite(profileDataSource.modifyGlobalProfile(GlobalProfileKey.of(player), profile -> {
            profile.setLastWorld(world);
            if (config.getApplyPlayerdataOnJoin()) {
                profile.setLoadOnLogin(true);
            }
        }), player.getName());
    }

    private void verifyCorrectWorld(Player player, String world, GlobalProfile globalProfile) {
        if (Strings.isNullOrEmpty(globalProfile.getLastWorld())) {
            globalProfile.setLastWorld(world);
        } else {
            if (!world.equals(globalProfile.getLastWorld())) {
                Logging.fine("Player did not spawn in the world they were last reported to be in!");
                new WorldChangeShareHandler(this.inventories, player,
                        globalProfile.getLastWorld(), world).handleSharing();
                globalProfile.setLastWorld(world);
            }
        }
    }

    private void reconcileSavedOwner(Player player, PlayerInventoryCheckpoints.Owner owner) {
        String world = player.getWorld().getName();
        boolean separateModes = config.getEnableGamemodeShareHandling();
        if (!owner.world().equals(world)) {
            var toType = ProfileTypes.forPlayer(player);
            var fromType = separateModes ? ProfileTypes.forGameMode(owner.mode()) : toType;
            reportWrite(new WorldChangeShareHandler(inventories, player, owner.world(), world, fromType, toType, owner.mode().name())
                    .handleSharing(), player.getName());
        } else if (separateModes && owner.mode() != player.getGameMode()) {
            reportWrite(new GameModeShareHandler(inventories, player, owner.mode(), player.getGameMode())
                    .handleSharing(), player.getName());
        }
    }

    /**
     * Called when a player changes game modes.
     *
     * @param event The game mode change event.
     */
    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerGameModeChange(PlayerGameModeChangeEvent event) {
        if (event.isCancelled()) {
            return;
        }
        Player player = event.getPlayer();
        String world = player.getWorld().getName();
        WorldAndMode previous = currentProfiles.get(player.getUniqueId());
        if (previous == null || !previous.world().equals(world)) {
            // Join and world-change handlers apply the destination profile once the mode is set.
            return;
        }
        try {
            if (config.getEnableGamemodeShareHandling()) {
                inventories.getStorageRuntime().checkHealthy();
                FutureNow.get(SingleShareWriter.of(inventories, player, Sharables.LAST_LOCATION)
                        .writeModeDeparture(player.getLocation().clone()));
                reportWrite(new GameModeShareHandler(inventories, player, player.getGameMode(), event.getNewGameMode())
                        .handleSharing(), player.getName());
            } else {
                history.capture(player, HistoryTrigger.GAME_MODE_CHANGE);
            }
            currentProfiles.put(player.getUniqueId(), new WorldAndMode(world, event.getNewGameMode()));
        } catch (RuntimeException failure) {
            event.setCancelled(true);
            player.sendMessage(LOAD_FAILED);
            inventories.getLogger().log(Level.SEVERE, "Game-mode profile load failed for " + player.getName(), failure);
            return;
        }
        checkpoints.profileApplied(player, world, event.getNewGameMode());
    }

    /**
     * Called when a player changes worlds.
     *
     * @param event The world change event.
     */
    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerChangedWorld(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        World fromWorld = event.getFrom();
        World toWorld = player.getWorld();

        // A precaution..  Will this ever be true?
        if (fromWorld.equals(toWorld)) {
            Logging.fine("PlayerChangedWorldEvent fired when player travelling in same world.");
            return;
        }
        if (config.getEnableGamemodeShareHandling() && currentProfiles.containsKey(player.getUniqueId())) {
            inventories.enforceDestinationGameMode(player);
            if (!player.getWorld().equals(toWorld)) {
                return;
            }
        }
        var previous = currentProfiles.put(player.getUniqueId(), new WorldAndMode(toWorld.getName(), player.getGameMode()));
        var toType = ProfileTypes.forPlayer(player);
        var fromType = config.getEnableGamemodeShareHandling() && previous != null
                && previous.world().equals(fromWorld.getName())
                ? ProfileTypes.forGameMode(previous.mode()) : toType;
        String fromMode = previous != null && previous.world().equals(fromWorld.getName())
                ? previous.mode().name() : player.getGameMode().name();
        try {
            reportWrite(new WorldChangeShareHandler(inventories, player, fromWorld.getName(), toWorld.getName(), fromType, toType, fromMode)
                    .handleSharing(), player.getName());
        } catch (ProfileLoadException failure) {
            disconnectAfterReadFailure(player, failure);
            return;
        }
        reportWrite(profileDataSource.modifyGlobalProfile(
                GlobalProfileKey.of(player), profile -> profile.setLastWorld(toWorld.getName())), player.getName());
        checkpoints.profileApplied(player, toWorld.getName(), player.getGameMode());
    }

    /**
     * Called when a player teleports.
     *
     * @param event The player teleport event.
     */
    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerTeleport(PlayerTeleportEvent event) {
        if (event.isCancelled()
                || event.getTo() == null
                || event.getFrom().getWorld().equals(event.getTo().getWorld())) {
            return;
        }

        Player player = event.getPlayer();
        try {
            inventories.getStorageRuntime().checkHealthy();
        } catch (RuntimeException failure) {
            event.setCancelled(true);
            player.sendMessage(LOAD_FAILED);
            return;
        }
        if (!player.isDead() || !config.getResetLastLocationOnDeath()) {
            SingleShareWriter.of(this.inventories, player, event.getFrom().getWorld().getName(),
                    ProfileTypes.forPlayer(player), Sharables.LAST_LOCATION).write(event.getFrom().clone(), false).join();
        }

        // Possibly prevents item duping exploit
        player.closeInventory();
    }

    /**
     * Called when a player dies.
     *
     * @param event The player death event.
     */
    @EventMethod
    @IgnoreIfCancelled
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        history.capture(player, HistoryTrigger.DEATH);
        String world = player.getWorld().getName();
        var groups = worldGroupManager.getGroupsForWorld(world);
        var worldContainer = profileContainerStoreProvider.getStore(ContainerType.WORLD).getContainer(world);
        boolean resetLocation = config.getResetLastLocationOnDeath()
                && config.getActiveOptionalShares().contains(Sharables.LAST_LOCATION);
        var profiles = new LinkedHashMap<ProfileKey, PlayerProfile>();
        resetStatsOnDeath(event, worldContainer.getProfileKey(player),
                resetLocation && (!groups.isEmpty() || config.getUseOptionalsForUngroupedWorlds()), profiles);
        for (WorldGroup group : groups) {
            resetStatsOnDeath(event, group.getGroupProfileContainer().getProfileKey(player),
                    resetLocation && group.getApplicableShares().contains(Sharables.LAST_LOCATION), profiles);
        }
        profiles.values().forEach(profileDataSource::updatePlayerProfile);
    }

    private void resetStatsOnDeath(PlayerDeathEvent event, ProfileKey key, boolean resetLocation,
                                   Map<ProfileKey, PlayerProfile> profiles) {
        setDeathShare(profiles, key, Sharables.LEVEL, event.getNewLevel());
        setDeathShare(profiles, key, Sharables.EXPERIENCE, (float) event.getNewExp());
        setDeathShare(profiles, key, Sharables.TOTAL_EXPERIENCE, event.getNewTotalExp());
        if (resetLocation) {
            setDeathShare(profiles, key, Sharables.LAST_LOCATION, null);
        }
    }

    private <T> void setDeathShare(Map<ProfileKey, PlayerProfile> profiles, ProfileKey key, Sharable<T> share, T value) {
        var profile = profiles.computeIfAbsent(ownership.resolve(key, share),
                owner -> FutureNow.get(profileDataSource.getPlayerProfile(owner)));
        profile.set(share, value);
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.MONITOR)
    void playerRespawn(PlayerRespawnEvent event) {
        Location respawnLoc = event.getRespawnLocation();
        if (respawnLoc == null) {
            // This probably only happens if a naughty plugin sets the location to null...
            return;
        }
        final Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(
                inventories,
                () -> {
                    if (player.isOnline()) {
                        String world = player.getWorld().getName();
                        verifyCorrectWorld(player, world, FutureNow.get(profileDataSource.getGlobalProfile(GlobalProfileKey.of(player))));
                        checkpoints.profileApplied(player, world, player.getGameMode());
                    }
                },
                2L);
    }

    @EventMethod
    @IgnoreIfCancelled
    @DefaultEventPriority(EventPriority.HIGH)
    void entityPortal(EntityPortalEvent event) {
        Entity entity = event.getEntity();
        if (!(entity instanceof Item) && !(entity instanceof InventoryHolder)) {
            return;
        }

        World fromWorld = event.getFrom().getWorld();
        if (fromWorld == null) {
            // Apparently this happens sometimes.
            Logging.fine("Entity %s attempted to go from null world", entity);
            return;
        }

        Location toLocation = event.getTo();
        if (toLocation == null) {
            // Apparently this happens sometimes.
            Logging.fine("Entity %s attempted to go to null location", entity);
            return;
        }
        World toWorld = toLocation.getWorld();
        if (toWorld == null) {
            // Apparently this also happens sometimes.
            Logging.fine("Entity %s attempted to go to null world", entity);
            return;
        }

        if (fromWorld.equals(toWorld)) {
            return;
        }

        List<WorldGroup> fromGroups = worldGroupManager.getGroupsForWorld(fromWorld.getName());
        List<WorldGroup> toGroups = worldGroupManager.getGroupsForWorld(toWorld.getName());
        // We only care about the groups that have the inventory sharable
        fromGroups = fromGroups.stream().filter(it -> it.isSharing(Sharables.INVENTORY)).toList();
        toGroups = toGroups.stream().filter(it -> it.isSharing(Sharables.INVENTORY)).toList();
        for (WorldGroup fromGroup : fromGroups) {
            if (toGroups.contains(fromGroup)) {
                Logging.finest("Allowing item or inventory holding %s to go from world %s to world %s", entity,
                        fromWorld.getName(), toWorld.getName());
                // The from and to destinations share at least one group that has the inventory sharable.
                return;
            }
        }

        Logging.finest("Disallowing item or inventory holding %s to go from world %s to world %s since these" +
                        "worlds do not share inventories", entity, fromWorld.getName(), toWorld.getName());
        event.setCancelled(true);
    }

    @EventMethod
    void worldUnload(WorldUnloadEvent event) {
        String unloadWorldName = event.getWorld().getName();

        Logging.finer("Clearing data for world/groups container with '%s' world.", unloadWorldName);

        var fromWorldProfileContainer = profileContainerStoreProvider.getStore(ContainerType.WORLD)
                .getContainer(unloadWorldName);
        fromWorldProfileContainer.clearContainerCache();

        List<WorldGroup> fromGroups = worldGroupManager.getGroupsForWorld(unloadWorldName);
        for (WorldGroup fromGroup : fromGroups) {
            fromGroup.getGroupProfileContainer().clearContainerCache();
        }
    }
}
