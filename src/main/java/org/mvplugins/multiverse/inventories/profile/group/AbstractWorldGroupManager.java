package org.mvplugins.multiverse.inventories.profile.group;

import com.dumptruckman.minecraft.util.Logging;
import jakarta.inject.Provider;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.jvnet.hk2.annotations.Contract;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import org.jetbrains.annotations.NotNull;
import io.vavr.Tuple;
import io.vavr.Tuple2;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStoreProvider;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

/**
 * Abstract implementation of GroupManager with no persistence of groups.
 */
@Contract
abstract sealed class AbstractWorldGroupManager implements WorldGroupManager permits YamlWorldGroupManager {

    static final String DEFAULT_GROUP_NAME = "default";
    protected volatile Map<String, WorldGroup> groupNamesMap = Map.of();
    protected final MultiverseInventories plugin;
    protected final Provider<MVCommandManager> commandManager;
    protected final InventoriesConfig inventoriesConfig;
    protected final ProfileContainerStoreProvider profileContainerStoreProvider;

    AbstractWorldGroupManager(
            @NotNull MultiverseInventories plugin,
            @NotNull Provider<MVCommandManager> commandManager,
            @NotNull InventoriesConfig config,
            @NotNull ProfileContainerStoreProvider profileContainerStoreProvider) {
        this.plugin = plugin;
        this.commandManager = commandManager;
        this.inventoriesConfig = config;
        this.profileContainerStoreProvider = profileContainerStoreProvider;

        Bukkit.getPluginManager().registerEvents(new WorldChangeListener(), plugin);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public WorldGroup getGroup(String groupName) {
        var group = groupNamesMap.get(groupName.toLowerCase(Locale.ROOT));
        return group == null ? null : group.copy();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<WorldGroup> getGroups() {
        return groupNamesMap.values().stream().map(WorldGroup::copy).toList();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<WorldGroup> getGroupsForWorld(String worldName) {
        return groupsForWorld(groupNamesMap, worldName, inventoriesConfig.getDefaultUngroupedWorlds())
                .stream().map(WorldGroup::copy).toList();
    }

    protected List<WorldGroup> groupsForWorld(Map<String, WorldGroup> groups, String worldName, boolean defaultUngrouped) {
        List<WorldGroup> worldGroups = new ArrayList<>();
        for (WorldGroup worldGroup : groups.values()) {
            if (worldGroup.containsWorld(worldName)) {
                worldGroups.add(worldGroup);
            }
        }
        if (worldGroups.isEmpty() && defaultUngrouped &&
                Bukkit.getWorld(worldName.toLowerCase(Locale.ROOT)) != null) {
            var group = groups.get(DEFAULT_GROUP_NAME);
            worldGroups.add(group == null ? defaultFallback() : group);
        }
        return worldGroups;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public boolean hasConfiguredGroup(String worldName) {
        return groupNamesMap.values().stream()
                .anyMatch(worldGroup -> worldGroup.containsWorld(worldName));
    }

    /**
     * Retrieves all of the World Groups mapped to their names.
     *
     * @return Map of Group Name -> World Group
     */
    protected Map<String, WorldGroup> getGroupNames() {
        return groupNamesMap;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public WorldGroup newEmptyGroup(String name) {
        if (getGroup(name) != null) {
            return null;
        }
        return new WorldGroup(this, profileContainerStoreProvider, inventoriesConfig, name);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void createDefaultGroup() {
        if (getGroup(DEFAULT_GROUP_NAME) != null) {
            return;
        }
        WorldGroup worldGroup = initialDefaultGroup();
        updateGroup(worldGroup);
        Logging.info("Created a default group for you containing all of your default worlds: "
                + String.join(", ", worldGroup.getConfigWorlds()));
    }

    protected WorldGroup initialDefaultGroup() {
        World defaultWorld = Bukkit.getWorlds().getFirst();
        World defaultNether = Bukkit.getWorld(defaultWorld.getName() + "_nether");
        World defaultEnd = Bukkit.getWorld(defaultWorld.getName() + "_the_end");
        WorldGroup worldGroup = defaultFallback();
        worldGroup.addWorld(defaultWorld.getName(), false);
        if (defaultNether != null) {
            worldGroup.addWorld(defaultNether.getName(), false);
        }
        if (defaultEnd != null) {
            worldGroup.addWorld(defaultEnd.getName(), false);
        }
        return worldGroup;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public WorldGroup getDefaultGroup() {
        WorldGroup group = getGroup(DEFAULT_GROUP_NAME);
        return group == null ? defaultFallback() : group;
    }

    private WorldGroup defaultFallback() {
        var group = new WorldGroup(this, profileContainerStoreProvider, inventoriesConfig, DEFAULT_GROUP_NAME);
        group.getShares().mergeShares(Sharables.allOf());
        group.recalculateApplicableShares();
        return group;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public GroupingConflictResult checkForConflicts() {
        List<GroupingConflict> conflicts = new ArrayList<>();
        Set<Tuple2<WorldGroup, WorldGroup>> checkedPairs = new HashSet<>();
        for (WorldGroup checkingGroup : getGroupNames().values()) {
            for (String worldName : checkingGroup.getApplicableWorlds()) {
                for (WorldGroup worldGroup : groupsForWorld(groupNamesMap, worldName, inventoriesConfig.getDefaultUngroupedWorlds())) {
                    checkConflict(checkingGroup, worldGroup, checkedPairs, conflicts);
                }
            }
        }
        return new GroupingConflictResult(conflicts);
    }

    private void checkConflict(WorldGroup checkingGroup,
                               WorldGroup worldGroup,
                               Set<Tuple2<WorldGroup, WorldGroup>> checkedPairs,
                               List<GroupingConflict> conflicts) {
        if (checkingGroup.getName().equals(worldGroup.getName())) {
            // Don't check against itself.
            return;
        }
        if (checkedPairs.contains(new Tuple2<>(checkingGroup, worldGroup))) {
            // Already checked this pair.
            return;
        }
        if (checkedPairs.contains(new Tuple2<>(worldGroup, checkingGroup))) {
            // Already checked this pair in the opposite order.
            return;
        }
        Logging.finer("Checking conflict between %s and %s", checkingGroup.getName(), worldGroup.getName());
        checkedPairs.add(new Tuple2<>(checkingGroup, worldGroup));
        Shares conflictingShares = worldGroup.getApplicableShares().compare(checkingGroup.getApplicableShares());
        if (conflictingShares.isEmpty()) {
            // No overlapping shares.
            return;
        }
        Logging.finer("Conflict found for %s and %s", checkingGroup.getName(), worldGroup.getName());
        conflicts.add(new GroupingConflict(checkingGroup, worldGroup, Sharables.fromShares(conflictingShares)));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<GroupingConflict> checkGroups() {
        return checkForConflicts().getConflicts();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void checkForConflicts(MVCommandIssuer issuer) {
        if (issuer == null) {
            issuer = commandManager.get().getCommandIssuer(Bukkit.getConsoleSender());
        }
        issuer.sendInfo(MVInvi18n.CONFLICT_CHECKING);
        GroupingConflictResult groupingConflictResult = checkForConflicts();
        if (groupingConflictResult.hasConflict()) {
            groupingConflictResult.sendConflictIssue(issuer);
        } else {
            issuer.sendInfo(MVInvi18n.CONFLICT_NOTFOUND);
        }
    }

    @Override
    public void recalculateApplicableShares() {
        getGroupNames().values().forEach(WorldGroup::recalculateApplicableShares);
    }

    @Override
    public void recalculateApplicableWorlds() {
        groupNamesMap.values().forEach(WorldGroup::recalculateApplicableWorlds);
    }

    private class WorldChangeListener implements Listener {
        @EventHandler
        void onWorldLoad(WorldLoadEvent event) {
            groupNamesMap.values().forEach(group -> group.addApplicableWorld(event.getWorld().getName()));
        }

        @EventHandler(ignoreCancelled = true, priority = org.bukkit.event.EventPriority.MONITOR)
        void onWorldUnload(WorldUnloadEvent event) {
            groupNamesMap.values().forEach(group -> group.removeApplicableWorld(event.getWorld().getName()));
        }
    }
}
