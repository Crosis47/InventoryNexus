package org.mvplugins.multiverse.inventories.handleshare;

import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.event.ReadOnlyShareHandlingEvent;
import org.mvplugins.multiverse.inventories.event.ShareHandlingEvent;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.List;

public final class ReadOnlyShareHandler extends ShareHandler {

    private final String world;
    private final ProfileType mode;

    public ReadOnlyShareHandler(MultiverseInventories inventories, Player player) {
        this(inventories, player, player.getWorld().getName(), ProfileTypes.forPlayer(player));
    }

    private ReadOnlyShareHandler(MultiverseInventories inventories, Player player, String world, ProfileType mode) {
        super(inventories, player);
        this.world = world;
        this.mode = mode;
    }

    public static List<PersistingProfile> owners(MultiverseInventories inventories, Player player, String world, ProfileType mode) {
        var handler = new ReadOnlyShareHandler(inventories, player, world, mode);
        handler.prepareProfiles();
        return List.copyOf(handler.affectedProfiles.getReadProfiles());
    }

    @Override
    protected void prepareProfiles() {
        List<WorldGroup> worldGroups = worldGroupManager.getGroupsForWorld(world);
        Shares unhandledShares = worldGroups.isEmpty() && !inventoriesConfig.getUseOptionalsForUngroupedWorlds()
                ? Sharables.standardOf() : Sharables.enabledOf();
        for (WorldGroup worldGroup : worldGroups) {
            affectedProfiles.addReadProfile(worldGroup.getGroupProfileContainer().getProfileKey(mode, player), worldGroup.getApplicableShares());
            unhandledShares.removeAll(worldGroup.getApplicableShares());
            unhandledShares.removeAll(worldGroup.getDisabledShares());
        }
        if (!unhandledShares.isEmpty()) {
            affectedProfiles.addReadProfile(
                    worldProfileContainerStore.getContainer(world).getProfileKey(mode, player),
                    unhandledShares
            );
        }
    }

    @Override
    protected ShareHandlingEvent createEvent() {
        return new ReadOnlyShareHandlingEvent(player, affectedProfiles);
    }
}
