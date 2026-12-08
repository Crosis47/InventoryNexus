package org.mvplugins.multiverse.inventories.handleshare;

import org.bukkit.entity.Player;
import org.bukkit.Location;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.event.ShareHandlingEvent;
import org.mvplugins.multiverse.inventories.event.WriteOnlyShareHandlingEvent;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.data.ProfileDataSnapshot;
import org.mvplugins.multiverse.inventories.share.Sharables;

import java.util.concurrent.CompletableFuture;

public final class WriteOnlyShareHandler extends ShareHandler {

    private final String worldName;
    private final ProfileType profileType;
    private Location departure;

    public WriteOnlyShareHandler(MultiverseInventories inventories, Player player) {
        this(inventories, player, player.getWorld().getName(), ProfileTypes.forPlayer(player));
    }

    public WriteOnlyShareHandler(MultiverseInventories inventories, Player player, String worldName, ProfileType profileType) {
        super(inventories, player);
        this.worldName = worldName;
        this.profileType = profileType;
    }

    /** Saves the owner of the carried inventory even if a share event vetoed an earlier switch. */
    public static CompletableFuture<Void> saveActiveProfile(MultiverseInventories inventories, Player player) {
        var locator = inventories.getServiceLocator();
        var owner = locator.getService(PlayerInventoryCheckpoints.class).activeOwner(player);
        var config = locator.getService(org.mvplugins.multiverse.inventories.config.InventoriesConfig.class);
        var handler = new WriteOnlyShareHandler(inventories, player, owner.world(),
                config.getEnableGamemodeShareHandling() ? ProfileTypes.forGameMode(owner.mode()) : ProfileTypes.getDefault());
        return handler.saveActiveProfile();
    }

    private CompletableFuture<Void> saveActiveProfile() {
        try {
            var location = player.getLocation();
            if (worldName.equals(location.getWorld().getName())) {
                departure = location.clone();
            }
        } catch (RuntimeException error) {
            inventories.getLogger().log(java.util.logging.Level.WARNING,
                    "Could not capture the last location for " + player.getName(), error);
        }
        var key = GlobalProfileKey.of(player);
        boolean loadOnLogin = inventoriesConfig.getApplyPlayerdataOnJoin();
        return handleSharingWithOutcome().thenCompose(outcome -> switch (outcome) {
            case APPLIED -> profileDataStore.modifyGlobalProfile(key, profile -> {
                    profile.setLastWorld(worldName);
                    if (loadOnLogin) {
                        profile.setLoadOnLogin(true);
                    }
                });
            case UNCHANGED -> CompletableFuture.completedFuture(null);
            case VETOED -> CompletableFuture.failedFuture(new IllegalStateException("Outgoing profile save was cancelled"));
        });
    }

    @Override
    protected ProfileDataSnapshot getSnapshot() {
        var snapshot = super.getSnapshot();
        if (departure != null) {
            snapshot.set(Sharables.LAST_LOCATION, departure);
        }
        return snapshot;
    }

    @Override
    protected void prepareProfiles() {
        affectedProfiles.addResolvedProfiles(ownership.policy().profiles(player, worldName, profileType, true), false);
    }

    @Override
    protected ShareHandlingEvent createEvent() {
        return new WriteOnlyShareHandlingEvent(player, affectedProfiles);
    }
}
