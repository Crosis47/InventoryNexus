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
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStore;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStoreProvider;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.util.FutureNow;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
        return handleSharingWithOutcome().thenApply(ignored -> null);
    }

    public CompletableFuture<ShareTransitionOutcome> handleSharingWithOutcome() {
        long startTime = System.nanoTime();
        this.prepareProfiles();
        ShareHandlingEvent event = this.createEvent();
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            Logging.fine("Share handling has been cancelled by another plugin!");
            return CompletableFuture.completedFuture(ShareTransitionOutcome.VETOED);
        }
        logAffectedProfilesCount();
        var storage = inventories.getStorageRuntime();
        // Reserve part of a 50 ms tick for Paper and the other handlers on this event.
        long deadline = startTime + TimeUnit.MILLISECONDS.toNanos(25);
        try {
            storage.checkHealthy();
            var reads = affectedProfiles.getReadProfiles().stream().filter(profile -> !profile.getShares().isEmpty()).toList();
            var writes = affectedProfiles.getWriteProfiles().stream().filter(profile -> !profile.getShares().isEmpty()).toList();
            var incoming = reads.stream()
                    .map(profile -> profileDataStore.getPlayerProfile(profile.getProfileKey())).toList();
            if (reads.isEmpty() && writes.isEmpty()) {
                return CompletableFuture.completedFuture(ShareTransitionOutcome.UNCHANGED);
            }
            if (!incoming.isEmpty()) {
                player.closeInventory();
            }
            captureHistory();
            var outgoing = prepareOutgoing(writes, getSnapshot().snapshotForStorage());
            if (this instanceof WriteOnlyShareHandler) {
                return outgoing.thenCompose(profiles -> storage.saveOutgoingProfiles(profileDataStore, profiles))
                        .thenApply(ignored -> ShareTransitionOutcome.APPLIED);
            }
            FutureNow.before(CompletableFuture.allOf(incoming.toArray(CompletableFuture[]::new)), deadline);
            var snapshots = FutureNow.before(outgoing, deadline);
            if (!incoming.isEmpty() && (this instanceof GameModeShareHandler || this instanceof WorldChangeShareHandler)) {
                inventories.getServiceLocator().getService(PlayerInventoryCheckpoints.class).beforeProfileSwitch(player);
            }
            if (!snapshots.isEmpty()) {
                FutureNow.requireTimeBefore(deadline);
                var accepted = storage.saveOutgoingProfiles(profileDataStore, snapshots);
                FutureNow.before(accepted, deadline);
            }
            updatePlayer(reads, incoming.stream().map(CompletableFuture::join).toList(), deadline);
            return CompletableFuture.completedFuture(ShareTransitionOutcome.APPLIED);
        } catch (RuntimeException error) {
            throw new ProfileLoadException(player.getName(), error);
        } finally {
            logHandlingComplete((System.nanoTime() - startTime) / 1000000.0, event);
        }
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

    protected ProfileDataSnapshot getSnapshot() {
        ProfileDataSnapshot profileDataSnapshot = new ProfileDataSnapshot();
        var shares = Sharables.noneOf();
        affectedProfiles.getWriteProfiles().forEach(profile -> shares.addAll(profile.getShares()));
        shares.forEach(sharable -> sharable.getHandler().updateProfile(profileDataSnapshot, player));
        return profileDataSnapshot;
    }

    private void updatePlayer(List<PersistingProfile> reads, List<PlayerProfile> incoming, long deadline) {
        if (incoming.isEmpty()) {
            return;
        }
        var retained = new ProfileDataSnapshot();
        var inventoryShares = Sharables.fromSharables(Sharables.INVENTORY, Sharables.ARMOR,
                Sharables.OFF_HAND, Sharables.ENDER_CHEST);
        inventoryShares.forEach(share -> share.getHandler().updateProfile(retained, player));
        var rollback = retained.snapshotForStorage();
        FutureNow.requireTimeBefore(deadline);
        playerShareHandlingState.setPlayerAffectedProfiles(player, affectedProfiles);
        try {
            var loaded = incoming.iterator();
            for (PersistingProfile readProfile : reads) {
                ShareHandlingUpdater.applyProfile(player, readProfile, loaded.next());
            }
        } catch (RuntimeException failure) {
            for (var share : inventoryShares) {
                try {
                    share.getHandler().updatePlayer(player, rollback);
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            throw failure;
        } finally {
            playerShareHandlingState.removePlayerAffectedProfiles(player);
        }
    }

    private CompletableFuture<List<PlayerProfile>> prepareOutgoing(List<PersistingProfile> writes, ProfileDataSnapshot snapshot) {
        var sharesByOwner = new LinkedHashMap<ProfileKey, Shares>();
        for (var profile : writes) {
            sharesByOwner.computeIfAbsent(profile.getProfileKey(), ignored -> Sharables.noneOf()).addAll(profile.getShares());
        }
        var pending = sharesByOwner.entrySet().stream().map(entry ->
                profileDataStore.getPlayerProfile(entry.getKey()).thenApply(profile -> {
                    var outgoing = profile.clone();
                    outgoing.update(snapshot, entry.getValue());
                    return outgoing.snapshotForStorage();
                })).toList();
        return CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> pending.stream().map(CompletableFuture::join).toList());
    }

    private void logHandlingComplete(double timeTaken, ShareHandlingEvent event) {
        Logging.fine("=== %s complete for %s | \u001B[32mtime taken: %4.4f ms\u001B[0m ===",
                player.getName(), event.getEventName(), timeTaken);
    }
}
