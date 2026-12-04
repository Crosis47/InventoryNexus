package org.mvplugins.multiverse.inventories.handleshare;

import com.dumptruckman.minecraft.util.Logging;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.event.ShareHandlingEvent;
import org.mvplugins.multiverse.inventories.profile.data.ProfileDataSnapshot;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStore;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStoreProvider;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.util.FutureNow;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Abstract class for handling sharing of data between worlds and game modes.
 */
sealed abstract class ShareHandler permits GameModeShareHandler, ReadOnlyShareHandler, WorldChangeShareHandler, WriteOnlyShareHandler {

    protected final Player player;
    protected final AffectedProfiles affectedProfiles;

    protected final MultiverseInventories inventories;
    protected final ProfileDataSource profileDataStore;
    protected final InventoriesConfig inventoriesConfig;
    protected final WorldGroupManager worldGroupManager;
    protected final ProfileOwnership ownership;
    protected final InventoryHistory history;
    protected final ProfileContainerStore worldProfileContainerStore;
    private final PlayerShareHandlingState playerShareHandlingState;

    ShareHandler(MultiverseInventories inventories, Player player) {
        this(inventories, player, false);
    }

    ShareHandler(MultiverseInventories inventories, Player player, boolean modeOnly) {
        this.player = player;

        this.inventories = inventories;
        this.ownership = inventories.getServiceLocator().getService(ProfileOwnership.class);
        this.history = inventories.getServiceLocator().getService(InventoryHistory.class);
        this.affectedProfiles = new AffectedProfiles(ownership, modeOnly);
        this.profileDataStore = inventories.getServiceLocator().getService(ProfileDataSource.class);
        this.inventoriesConfig = inventories.getServiceLocator().getService(InventoriesConfig.class);
        this.worldGroupManager = inventories.getServiceLocator().getService(WorldGroupManager.class);
        this.worldProfileContainerStore = inventories.getServiceLocator()
                .getService(ProfileContainerStoreProvider.class)
                .getStore(ContainerType.WORLD);
        this.playerShareHandlingState = inventories.getServiceLocator().getService(PlayerShareHandlingState.class);
    }

    /**
     * Finalizes the transfer from one world to another.  This handles the switching
     * inventories/stats for a player and persisting the changes.
     */
    public CompletableFuture<Void> handleSharing() {
        long startTime = System.nanoTime();
        boolean checkpoint = inventories.getStorageRuntime().usesMariaDb() && !(this instanceof WriteOnlyShareHandler);
        if (checkpoint) {
            try {
                inventories.getStorageRuntime().checkHealthy();
            } catch (RuntimeException error) {
                throw new ProfileLoadException(player.getName(), error);
            }
        }
        this.prepareProfiles();
        ShareHandlingEvent event = this.createEvent();
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            Logging.fine("Share handling has been cancelled by another plugin!");
            return CompletableFuture.completedFuture(null);
        }
        logAffectedProfilesCount();
        List<PlayerProfile> incoming = loadIncomingProfiles();
        captureHistory();
        if (!incoming.isEmpty() && (this instanceof GameModeShareHandler || this instanceof WorldChangeShareHandler)) {
            inventories.getServiceLocator().getService(PlayerInventoryCheckpoints.class).beforeProfileSwitch(player);
        }
        ProfileDataSnapshot snapshot = getSnapshot();
        CompletableFuture<Void> future;
        if (checkpoint) {
            try {
                future = updateProfiles(snapshot);
                if (!future.isDone()) {
                    throw new IllegalStateException("The MariaDB checkpoint must finish before changing live player data");
                }
                future.join();
            } catch (RuntimeException error) {
                throw new ProfileLoadException(player.getName(), error);
            }
            updatePlayer(incoming);
        } else {
            updatePlayer(incoming);
            future = updateProfiles(snapshot);
        }
        double timeTaken = (System.nanoTime() - startTime) / 1000000.0;
        logHandlingComplete(timeTaken, event);
        return future;
    }

    protected abstract void prepareProfiles();

    protected void captureHistory() {
    }

    protected abstract ShareHandlingEvent createEvent();

    protected void logBypass() {
        Logging.fine(player.getName() + " has bypass permission for 1 or more world/groups!");
    }

    private void logAffectedProfilesCount() {
        int writeProfiles = affectedProfiles.getWriteProfiles().size();

        Logging.finer("Change affected by %d fromProfiles and %d toProfiles", writeProfiles,
                affectedProfiles.getReadProfiles().size());
    }

    private ProfileDataSnapshot getSnapshot() {
        ProfileDataSnapshot profileDataSnapshot = new ProfileDataSnapshot();
        var shares = Sharables.noneOf();
        affectedProfiles.getWriteProfiles().forEach(profile -> shares.addAll(profile.getShares()));
        shares.forEach(sharable -> sharable.getHandler().updateProfile(profileDataSnapshot, player));
        return profileDataSnapshot;
    }

    private List<PlayerProfile> loadIncomingProfiles() {
        try {
            var pending = affectedProfiles.getReadProfiles().stream()
                    .map(profile -> profileDataStore.getPlayerProfile(profile.getProfileKey())).toList();
            FutureNow.get(CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)));
            return pending.stream().map(CompletableFuture::join).toList();
        } catch (RuntimeException error) {
            throw new ProfileLoadException(player.getName(), error);
        }
    }

    private void updatePlayer(List<PlayerProfile> incoming) {
        playerShareHandlingState.setPlayerAffectedProfiles(player, affectedProfiles);
        try {
            var requested = affectedProfiles.getReadProfiles();
            var loaded = incoming.iterator();
            for (PersistingProfile readProfile : requested) {
                ShareHandlingUpdater.applyProfile(player, readProfile, loaded.next());
            }
        } finally {
            playerShareHandlingState.removePlayerAffectedProfiles(player);
        }
    }

    private CompletableFuture<Void> updateProfiles(ProfileDataSnapshot snapshot) {
        if (affectedProfiles.getWriteProfiles().isEmpty()) {
            Logging.finest("No profiles to write - nothing more to do.");
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.allOf(affectedProfiles.getWriteProfiles()
                .stream()
                .map(writeProfile -> updatePersistingProfile(writeProfile, snapshot))
                .toArray(CompletableFuture[]::new));
    }

    private CompletableFuture<Void> updatePersistingProfile(PersistingProfile persistingProfile, ProfileDataSnapshot snapshot) {
        if (persistingProfile.getShares().isEmpty()) {
            Logging.finest("No shares to write - nothing more to do.");
            return CompletableFuture.completedFuture(null);
        }
        return profileDataStore.getPlayerProfile(persistingProfile.getProfileKey())
                .thenCompose(playerProfile -> {
                    Logging.finer("Persisted: " + persistingProfile.getShares() + " to "
                            + playerProfile.getContainerType() + ":" + playerProfile.getContainerName()
                            + " (" + playerProfile.getProfileType() + ")"
                            + " for player " + playerProfile.getPlayerName());
                    playerProfile.update(snapshot, persistingProfile.getShares());
                    return profileDataStore.updatePlayerProfile(playerProfile);
                });
    }

    private void logHandlingComplete(double timeTaken, ShareHandlingEvent event) {
        Logging.fine("=== %s complete for %s | \u001B[32mtime taken: %4.4f ms\u001B[0m ===",
                player.getName(), event.getEventName(), timeTaken);
    }
}
