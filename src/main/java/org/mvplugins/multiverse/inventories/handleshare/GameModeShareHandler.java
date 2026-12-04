package org.mvplugins.multiverse.inventories.handleshare;

import com.dumptruckman.minecraft.util.Logging;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.event.GameModeChangeShareHandlingEvent;
import org.mvplugins.multiverse.inventories.event.ShareHandlingEvent;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainer;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.mvplugins.multiverse.inventories.util.Perm;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;

import java.util.List;

/**
 * GameMode change implementation of ShareHandler.
 */
public final class GameModeShareHandler extends ShareHandler {

    private final GameMode fromGameMode;
    private final GameMode toGameMode;
    private final ProfileType fromType;
    private final ProfileType toType;
    private final String world;
    private final List<WorldGroup> worldGroups;

    public GameModeShareHandler(MultiverseInventories inventories, Player player,
                         GameMode fromGameMode, GameMode toGameMode) {
        super(inventories, player, true);
        this.fromGameMode = fromGameMode;
        this.toGameMode = toGameMode;
        this.fromType = ProfileTypes.forGameMode(fromGameMode);
        this.toType = ProfileTypes.forGameMode(toGameMode);
        this.world = player.getWorld().getName();
        this.worldGroups = getAffectedWorldGroups();
    }

    private List<WorldGroup> getAffectedWorldGroups() {
        return worldGroupManager.getGroupsForWorld(world);
    }

    @Override
    protected ShareHandlingEvent createEvent() {
        return new GameModeChangeShareHandlingEvent(player, affectedProfiles, fromGameMode, toGameMode);
    }

    @Override
    protected void captureHistory() {
        history.capture(player, world, fromType, fromGameMode.name(), HistoryTrigger.GAME_MODE_CHANGE);
    }

    @Override
    protected void prepareProfiles() {
        Logging.fine("=== " + player.getName() + " changing game mode from: " + fromType
                + " to: " + toType + " for world: " + world + " ===");

        if (isPlayerAffectedByChange()) {
            addProfiles();
        } else if (inventoriesConfig.getAlwaysWriteWorldProfile()) {
            // Write to world profile to ensure data is saved incase bypass is removed
            affectedProfiles.addWriteProfile(
                    worldProfileContainerStore.getContainer(world).getProfileKey(fromType, player),
                    (worldGroups.isEmpty() && !inventoriesConfig.getUseOptionalsForUngroupedWorlds())
                            ? Sharables.standard()
                            : Sharables.enabled()
            );
        }
    }

    private boolean isPlayerAffectedByChange() {
        if (isPlayerBypassingChange()) {
            logBypass();
            return false;
        }
        return true;
    }

    private boolean isPlayerBypassingChange() {
        return Perm.BYPASS_WORLD.hasBypass(player, world)
                || Perm.BYPASS_GAME_MODE.hasBypass(player, toGameMode.name().toLowerCase());
    }

    private void addProfiles() {
        Shares handledShares = Sharables.noneOf();
        worldGroups.forEach(worldGroup -> addProfilesForWorldGroup(handledShares,worldGroup));
        Shares applicable = (worldGroups.isEmpty() && !inventoriesConfig.getUseOptionalsForUngroupedWorlds())
                ? Sharables.standardOf() : Sharables.enabledOf();
        Shares unhandledShares = Sharables.fromShares(applicable);
        unhandledShares.removeAll(handledShares);
        if (!unhandledShares.isEmpty()) {
            affectedProfiles.addReadProfile(worldProfileContainerStore.getContainer(world).getProfileKey(toType, player), unhandledShares);
        }

        if (inventoriesConfig.getAlwaysWriteWorldProfile()) {
            for (var group : worldGroups) {
                var common = ownership.sharedInAllModes(group.getGroupProfileContainer().getProfileKey(fromType, player));
                common.retainAll(group.getApplicableShares());
                applicable.removeAll(common);
            }
            affectedProfiles.addWriteProfile(worldProfileContainerStore.getContainer(world).getProfileKey(fromType, player), applicable);
        } else {
            if (!unhandledShares.isEmpty()) {
                affectedProfiles.addWriteProfile(worldProfileContainerStore.getContainer(world).getProfileKey(fromType, player), unhandledShares);
            }
        }
    }

    private void addProfilesForWorldGroup(Shares handledShares, WorldGroup worldGroup) {
        ProfileContainer container = worldGroup.getGroupProfileContainer();
        affectedProfiles.addWriteProfile(container.getProfileKey(fromType, player), worldGroup.getApplicableShares());
        affectedProfiles.addReadProfile(container.getProfileKey(toType, player), worldGroup.getApplicableShares());
        handledShares.addAll(worldGroup.getApplicableShares());
        handledShares.addAll(worldGroup.getDisabledShares());
    }
}
