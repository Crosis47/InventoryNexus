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
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.List;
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
        return handleSharingWithOutcome().thenCompose(outcome -> outcome == ShareTransitionOutcome.APPLIED
                ? profileDataStore.modifyGlobalProfile(key, profile -> {
                    profile.setLastWorld(worldName);
                    if (loadOnLogin) {
                        profile.setLoadOnLogin(true);
                    }
                }) : CompletableFuture.completedFuture(null));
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
        List<WorldGroup>  worldGroups = worldGroupManager.getGroupsForWorld(worldName);

        Shares applicable = worldGroups.isEmpty() && !inventoriesConfig.getUseOptionalsForUngroupedWorlds()
                ? Sharables.standardOf() : Sharables.enabledOf();
        Shares unhandledShares = Sharables.fromShares(applicable);
        for (WorldGroup worldGroup : worldGroups) {
            affectedProfiles.addWriteProfile(
                    worldGroup.getGroupProfileContainer().getProfileKey(profileType, player),
                    worldGroup.getApplicableShares()
            );
            unhandledShares.removeAll(worldGroup.getApplicableShares());
            unhandledShares.removeAll(worldGroup.getDisabledShares());
        }
        Shares sharesToWrite = inventoriesConfig.getAlwaysWriteWorldProfile()
                ? applicable
                : unhandledShares;
        if (!sharesToWrite.isEmpty()) {
            affectedProfiles.addWriteProfile(
                    worldProfileContainerStore.getContainer(worldName).getProfileKey(profileType, player),
                    sharesToWrite
            );
        }
    }

    @Override
    protected ShareHandlingEvent createEvent() {
        return new WriteOnlyShareHandlingEvent(player, affectedProfiles);
    }
}
