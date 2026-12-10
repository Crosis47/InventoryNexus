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
import org.mvplugins.multiverse.inventories.handleshare.ReadOnlyShareHandler;
import org.mvplugins.multiverse.inventories.handleshare.SavedInventoryOwners;
import org.mvplugins.multiverse.inventories.handleshare.ShareTransitionOutcome;
import org.mvplugins.multiverse.inventories.handleshare.SingleShareWriter;
import org.mvplugins.multiverse.inventories.handleshare.WorldChangeShareHandler;
import org.mvplugins.multiverse.inventories.handleshare.WriteOnlyShareHandler;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.PlayerNamesMapper;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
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
    private final Set<UUID> coordinatingWorldMode = new HashSet<>();
    private final Set<UUID> pendingRespawns = new HashSet<>();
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
            var pendingQuit = checkpoints.pendingQuit(event.getUniqueId());
            if (pendingQuit != null) {
                FutureNow.get(pendingQuit);
            }
            var pendingEdit = checkpoints.pendingInventoryEdit(event.getUniqueId());
            if (pendingEdit != null) {
                // A refused edit leaves the original profiles authoritative.
                FutureNow.get(pendingEdit.handle((ignored, failure) -> null));
            }
            inventories.getStorageRuntime().checkLogin(event.getUniqueId());
            verifyCorrectPlayerName(event.getUniqueId(), event.getName());
        } catch (RuntimeException failure) {
            inventories.getLogger().log(Level.SEVERE, "Could not verify the profile for " + event.getName(), failure);
            event.disallow(Result.KICK_OTHER, LOAD_FAILED);
            return;
        }

        long startTime = System.nanoTime();
        List<CompletableFuture<PlayerProfile>> profileFutures = new ArrayList<>();
        for (var type : ProfileTypes.getApplicableTypes()) {
            config.getPreloadDataOnJoinWorlds().forEach(worldName -> profileFutures.add(profileDataSource.getPlayerProfile(
                    ProfileKey.of(ContainerType.WORLD, worldName, type, event.getUniqueId(), event.getName()))));
            config.getPreloadDataOnJoinGroups().forEach(groupName -> profileFutures.add(profileDataSource.getPlayerProfile(
                    ProfileKey.of(ContainerType.GROUP, groupName, type, event.getUniqueId(), event.getName()))));
        }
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
        try {
            inventories.getStorageRuntime().checkHealthy();
            var pendingQuit = checkpoints.pendingQuit(player.getUniqueId());
            if (pendingQuit != null) {
                FutureNow.before(pendingQuit, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25));
            }
            var pendingEdit = checkpoints.pendingInventoryEdit(player.getUniqueId());
            if (pendingEdit != null) {
                FutureNow.before(pendingEdit.handle((ignored, failure) -> null),
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(25));
            }
            // The name can change between pre-login and join.
            verifyCorrectPlayerName(player.getUniqueId(), player.getName());
            GlobalProfile globalProfile = FutureNow.get(profileDataSource.getGlobalProfile(GlobalProfileKey.of(player)));
            String world = player.getWorld().getName();
            var reset = inventories.getStorageRuntime().resetGeneration()
                    .filter(generation -> checkpoints.needsSeasonalReset(player, generation));
            var source = checkpoints.savedOwner(player).orElseGet(() -> new PlayerInventoryCheckpoints.Owner(
                    Strings.isNullOrEmpty(globalProfile.getLastWorld()) ? world : globalProfile.getLastWorld(),
                    player.getGameMode()));
            boolean pendingLoad = globalProfile.shouldLoadOnLogin();
            var carried = reset.isPresent() ? java.util.Optional.<SavedInventoryOwners>empty() : checkpoints.savedInventoryOwners(player);
            var edited = ShareTransitionOutcome.UNCHANGED;
            var pendingInventory = globalProfile.inventoryReloadSlots();
            if (reset.isEmpty() && !pendingInventory.isEmpty()) {
                var routes = carried.orElseGet(() ->
                        SavedInventoryOwners.capture(ownership.policy(), player, source.world(), source.mode()));
                edited = ReadOnlyShareHandler.reloadEditedInventory(inventories, player, routes, pendingInventory);
                if (edited == ShareTransitionOutcome.VETOED) {
                    throw new IllegalStateException("An edited inventory reload was cancelled for " + player.getName());
                }
            }
            boolean policyChanged = carried.filter(saved -> !saved.reads().equals(
                    SavedInventoryOwners.capture(ownership.policy(), player, source.world(), source.mode()).reads())).isPresent();
            var destination = new PlayerInventoryCheckpoints.Owner(world, player.getGameMode());
            var outcome = reset.isPresent() ? ReadOnlyShareHandler.startSeason(inventories, player)
                    : pendingLoad
                    ? new ReadOnlyShareHandler(inventories, player).loadPendingProfile(source, destination)
                    : policyChanged ? ReadOnlyShareHandler.restoreAfterPolicyChange(inventories, player, carried.orElseThrow())
                    : reconcileSavedOwner(player, source);
            if ((policyChanged || reset.isPresent()) && outcome == ShareTransitionOutcome.VETOED) {
                throw new IllegalStateException("The player's profile handoff was cancelled for " + player.getName());
            }
            if (outcome == ShareTransitionOutcome.VETOED
                    || (reset.isEmpty() && pendingLoad && outcome == ShareTransitionOutcome.UNCHANGED)) {
                currentProfiles.put(player.getUniqueId(), new WorldAndMode(source.world(), source.mode()));
                checkpoints.retainOwner(player, source);
                if (edited == ShareTransitionOutcome.APPLIED && checkpoints.saveInventoryEdit(player)) {
                    globalProfile.clearInventoryReloads();
                    reportWrite(profileDataSource.updateGlobalProfile(globalProfile), player.getName());
                }
            } else {
                recordOwner(player, world, player.getGameMode());
                reset.ifPresent(generation -> checkpoints.markSeasonalResetApplied(player, generation));
                // The pending load remains replayable if native player data was not saved.
                boolean saved = (policyChanged || pendingLoad || reset.isPresent() || edited == ShareTransitionOutcome.APPLIED)
                        && checkpoints.saveAppliedProfile(player);
                boolean clearPendingLoad = pendingLoad && saved;
                globalProfile.setLastKnownName(player.getName());
                globalProfile.setLastWorld(world);
                if (clearPendingLoad) {
                    globalProfile.setLoadOnLogin(false);
                }
                if (edited == ShareTransitionOutcome.UNCHANGED || saved) {
                    globalProfile.clearInventoryReloads();
                }
                reportWrite(profileDataSource.updateGlobalProfile(globalProfile), player.getName());
            }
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
        currentProfiles.remove(player.getUniqueId());
        pendingRespawns.remove(player.getUniqueId());

        if (failedLoads.remove(player.getUniqueId())) {
            checkpoints.forget(player);
            history.left(player);
            return;
        }

        history.capture(player, HistoryTrigger.DISCONNECT);
        history.left(player);

        try {
            var write = WriteOnlyShareHandler.saveActiveProfile(inventories, player);
            checkpoints.trackQuit(player, write);
            reportWrite(write, player.getName());
        } catch (RuntimeException failure) {
            var write = CompletableFuture.<Void>failedFuture(failure);
            checkpoints.trackQuit(player, write);
            reportWrite(write, player.getName());
        } finally {
            checkpoints.forget(player);
        }
    }

    private ShareTransitionOutcome reconcileSavedOwner(Player player, PlayerInventoryCheckpoints.Owner owner) {
        String world = player.getWorld().getName();
        var destination = new PlayerInventoryCheckpoints.Owner(world, player.getGameMode());
        boolean separateModes = config.getEnableGamemodeShareHandling();
        if (!owner.world().equals(world)) {
            var toType = ProfileTypes.forPlayer(player);
            var fromType = separateModes ? ProfileTypes.forGameMode(owner.mode()) : toType;
            return new WorldChangeShareHandler(inventories, player, owner.world(), world, fromType, toType, owner.mode().name())
                    .handleProfileSwitch(owner, destination);
        }
        if (separateModes && owner.mode() != player.getGameMode()) {
            return new GameModeShareHandler(inventories, player, owner.mode(), player.getGameMode())
                    .handleProfileSwitch(owner, destination);
        }
        return ShareTransitionOutcome.UNCHANGED;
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
        if (previous == null || coordinatingWorldMode.contains(player.getUniqueId())) {
            // Join and world-change handlers apply the destination profile once the mode is set.
            return;
        }
        boolean separateModes = config.getEnableGamemodeShareHandling();
        if (!previous.world().equals(world)) {
            // A mode change cannot commit a world handoff that was vetoed.
            if (!separateModes) {
                history.capture(player, HistoryTrigger.GAME_MODE_CHANGE);
            }
            return;
        }
        try {
            if (separateModes) {
                if (previous.mode() != event.getNewGameMode()) {
                    recordLastLocation(player, () -> SingleShareWriter.of(inventories, player, world,
                            ProfileTypes.forGameMode(previous.mode()), Sharables.LAST_LOCATION)
                            .writeModeDeparture(player.getLocation().clone()));
                    var source = new PlayerInventoryCheckpoints.Owner(previous.world(), previous.mode());
                    var destination = new PlayerInventoryCheckpoints.Owner(world, event.getNewGameMode());
                    if (new GameModeShareHandler(inventories, player, previous.mode(), event.getNewGameMode())
                            .handleProfileSwitch(source, destination) == ShareTransitionOutcome.VETOED) {
                        return;
                    }
                }
            } else {
                history.capture(player, HistoryTrigger.GAME_MODE_CHANGE);
            }
        } catch (RuntimeException failure) {
            event.setCancelled(true);
            player.sendMessage(LOAD_FAILED);
            inventories.getLogger().log(Level.SEVERE, "Game-mode profile load failed for " + player.getName(), failure);
            return;
        }
        recordOwner(player, world, event.getNewGameMode());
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
        var uuid = player.getUniqueId();
        pendingRespawns.remove(uuid);
        var previous = currentProfiles.get(uuid);
        if (config.getEnableGamemodeShareHandling() && previous != null) {
            coordinatingWorldMode.add(uuid);
            try {
                inventories.enforceDestinationGameMode(player);
            } finally {
                coordinatingWorldMode.remove(uuid);
            }
            if (!player.getWorld().equals(toWorld)) {
                return;
            }
        }
        var source = previous == null ? new WorldAndMode(fromWorld.getName(), player.getGameMode()) : previous;
        changeWorldOwner(player, toWorld.getName(), source);
    }

    private void changeWorldOwner(Player player, String destination, WorldAndMode source) {
        try {
            if (reconcileSavedOwner(player, new PlayerInventoryCheckpoints.Owner(source.world(), source.mode()))
                    == ShareTransitionOutcome.VETOED) {
                return;
            }
        } catch (RuntimeException failure) {
            disconnectAfterReadFailure(player, failure);
            return;
        }
        recordOwner(player, destination, player.getGameMode());
        try {
            reportWrite(profileDataSource.modifyGlobalProfile(
                    GlobalProfileKey.of(player), profile -> profile.setLastWorld(destination)), player.getName());
        } catch (RuntimeException failure) {
            reportWrite(CompletableFuture.failedFuture(failure), player.getName());
        }
    }

    private void recordOwner(Player player, String world, GameMode mode) {
        var previous = currentProfiles.put(player.getUniqueId(), new WorldAndMode(world, mode));
        checkpoints.profileApplied(player, world, mode);
        if (previous == null || !previous.world().equals(world)) {
            warmWorldProfiles(player, world, config.getEnableGamemodeShareHandling()
                    ? ProfileTypes.forGameMode(mode) : ProfileTypes.getDefault());
        }
    }

    private void warmWorldProfiles(Player player, String world, ProfileType preferredType) {
        if (inventories.getStorageRuntime().usesMariaDb()) {
            return;
        }
        try {
            var types = new java.util.LinkedHashSet<ProfileType>();
            types.add(preferredType);
            types.addAll(ProfileTypes.getApplicableTypes());
            var groups = worldGroupManager.getGroupsForWorld(world);
            for (var type : types) {
                profileDataSource.getPlayerProfile(ProfileKey.of(ContainerType.WORLD, world, type, player));
                for (var group : groups) {
                    profileDataSource.getPlayerProfile(group.getGroupProfileContainer().getProfileKey(type, player));
                }
            }
        } catch (RuntimeException failure) {
            inventories.getLogger().log(Level.FINE, "Could not preload profiles for " + player.getName(), failure);
        }
    }

    private void recordLastLocation(Player player, java.util.function.Supplier<CompletableFuture<Void>> write) {
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5);
            FutureNow.before(write.get(), deadline);
        } catch (RuntimeException failure) {
            inventories.getLogger().log(Level.WARNING, "Could not record the last location for " + player.getName(), failure);
        }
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
        warmWorldProfiles(player, event.getTo().getWorld().getName(), ProfileTypes.forPlayer(player));
        if (!player.isDead() || !config.getResetLastLocationOnDeath()) {
            var owner = currentProfiles.get(player.getUniqueId());
            if (owner == null || owner.world().equals(event.getFrom().getWorld().getName())) {
                var type = owner != null && config.getEnableGamemodeShareHandling()
                        ? ProfileTypes.forGameMode(owner.mode()) : ProfileTypes.forPlayer(player);
                recordLastLocation(player, () -> SingleShareWriter.of(this.inventories, player,
                        event.getFrom().getWorld().getName(), type, Sharables.LAST_LOCATION)
                        .write(event.getFrom().clone(), false));
            }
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
        var uuid = player.getUniqueId();
        pendingRespawns.add(uuid);
        Bukkit.getScheduler().runTaskLater(
                inventories,
                () -> {
                    if (pendingRespawns.remove(uuid) && player.isOnline()) {
                        String world = player.getWorld().getName();
                        var source = currentProfiles.get(uuid);
                        if (source != null && !source.world().equals(world)) {
                            changeWorldOwner(player, world, source);
                        }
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
