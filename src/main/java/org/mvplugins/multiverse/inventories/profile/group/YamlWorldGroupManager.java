package org.mvplugins.multiverse.inventories.profile.group;

import jakarta.inject.Inject;
import jakarta.inject.Provider;
import io.vavr.control.Try;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership;
import org.mvplugins.multiverse.inventories.handleshare.PlayerShareHandlingState;
import org.mvplugins.multiverse.inventories.handleshare.SavedInventoryOwners;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import org.mvplugins.multiverse.inventories.internal.config.handle.StrictYaml;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.container.ProfileContainerStoreProvider;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.mvplugins.multiverse.inventories.util.GroupWorldNameValidator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
final class YamlWorldGroupManager extends AbstractWorldGroupManager {

    private final GroupWorldNameValidator worldNames;
    private final Path groupsFile;
    private YamlConfiguration groupsConfig;

    @Inject
    YamlWorldGroupManager(MultiverseInventories plugin, Provider<MVCommandManager> commandManager,
                          InventoriesConfig config, ProfileContainerStoreProvider store,
                          GroupWorldNameValidator worldNames) {
        super(plugin, commandManager, config, store);
        this.worldNames = worldNames;
        this.groupsFile = plugin.getDataFolder().toPath().resolve("groups.yml");
    }

    @Override
    public Try<Void> load() {
        return Try.run(() -> {
            requirePrimaryThread();
            var config = inventoriesConfig.groupLoadConfig();
            var candidate = new YamlConfiguration();
            boolean newFile = Files.notExists(groupsFile);
            if (!newFile) {
                candidate.loadFromString(StrictYaml.read(groupsFile));
            } else if (config.contains("groups")) {
                candidate.set("groups", config.get("groups"));
            } else if (groupsConfig == null && inventoriesConfig.getFirstRun() && !Bukkit.getWorlds().isEmpty()) {
                var group = initialDefaultGroup();
                candidate.createSection("groups." + group.getName(), serialize(group));
            }
            var groups = getGroupsFromConfig(candidate);
            validateOwners(groups, inventoriesConfig.groupLoadSettings());
            if (newFile) {
                save(candidate);
            }
            publish(candidate, groups);
        }).recoverWith(failure -> Try.failure(new GroupPolicyException("Could not activate groups.yml. " + failure.getMessage(), failure)));
    }

    private Map<String, WorldGroup> getGroupsFromConfig(YamlConfiguration candidate) {
        var groups = new LinkedHashMap<String, WorldGroup>();
        if (!candidate.contains("groups")) {
            return groups;
        }
        var section = requireSection(candidate, "groups", "groups");
        for (String name : section.getKeys(false)) {
            String field = "groups." + name;
            requireName(name, field);
            var group = deserializeGroup(name, requireSection(section, name, field));
            if (groups.putIfAbsent(key(name), group) != null) {
                throw new GroupPolicyException(field + " duplicates another group name ignoring case");
            }
        }
        return groups;
    }

    private WorldGroup deserializeGroup(String name, ConfigurationSection section) {
        var group = new WorldGroup(this, profileContainerStoreProvider, inventoriesConfig, name);
        String path = "groups." + name + ".";
        var worlds = strings(section, "worlds", path);
        for (int index = 0; index < worlds.size(); index++) {
            String world = worlds.get(index);
            if (!worldNames.validateWorldName(world)) {
                throw new GroupPolicyException(path + "worlds[" + index + "] has an invalid world name or pattern: " + world);
            }
        }
        group.addWorlds(worlds, false);
        readShares(section, "shares", path, group.getShares());
        readShares(section, "disabled-shares", path, group.getDisabledShares());
        if (section.contains("gamemode-shares")) {
            var rules = strings(section, "gamemode-shares", path);
            InventoriesConfig.validateShareRules(path + "gamemode-shares", rules);
            group.setGamemodeShares(rules);
        }
        if (section.contains("spawn")) {
            var spawn = requireSection(section, "spawn", path + "spawn");
            if (spawn.contains("world")) {
                Object world = spawn.get("world");
                if (!(world instanceof String nameValue) || nameValue.isBlank()) {
                    throw new GroupPolicyException(path + "spawn.world must be a world name");
                }
                group.setSpawnWorld(nameValue);
            }
            if (spawn.contains("priority")) {
                try {
                    group.setSpawnPriority(EventPriority.valueOf(spawn.getString("priority", "").toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException invalid) {
                    throw new GroupPolicyException(path + "spawn.priority must be a Bukkit event priority");
                }
            }
        }
        group.recalculateApplicableWorlds();
        return group;
    }

    private static List<String> strings(ConfigurationSection section, String field, String path) {
        if (!section.contains(field)) {
            return List.of();
        }
        if (!(section.get(field) instanceof List<?> list)) {
            throw new GroupPolicyException(path + field + " must be a list of strings");
        }
        for (int index = 0; index < list.size(); index++) {
            if (!(list.get(index) instanceof String value) || value.isBlank()) {
                throw new GroupPolicyException(path + field + "[" + index + "] must be a non-empty string");
            }
        }
        return list.stream().map(String.class::cast).toList();
    }

    private static void readShares(ConfigurationSection section, String field, String path, Shares result) {
        var list = strings(section, field, path);
        InventoriesConfig.validateShareRules(path + field, list);
        var names = list.stream().map(value -> value.strip().toLowerCase(Locale.ROOT)).toList();
        result.addAll(Sharables.fromList(names));
        result.removeAll(Sharables.negativeFromList(names));
    }

    private static ConfigurationSection requireSection(ConfigurationSection parent, String key, String field) {
        if (parent.get(key) instanceof ConfigurationSection section) {
            return section;
        }
        throw new GroupPolicyException(field + " must be a mapping");
    }

    private static String key(String group) {
        return group.toLowerCase(Locale.ROOT);
    }

    private static void requireName(String group, String field) {
        if (group.isBlank() || group.indexOf('.') >= 0 || group.indexOf('/') >= 0 || group.indexOf('\\') >= 0) {
            throw new GroupPolicyException(field + " has an invalid group name");
        }
    }

    @Override
    public void validateSettings(ProfileOwnership.Settings settings) {
        requirePrimaryThread();
        validateOwners(groupNamesMap, settings);
    }

    private void validateOwners(Map<String, WorldGroup> candidate, ProfileOwnership.Settings settings) {
        // During startup no inventories have been admitted under this manager.
        if (groupsConfig == null) {
            return;
        }
        var currentSettings = inventoriesConfig.ownerSettings();
        var current = new ProfileOwnership.Policy(currentSettings,
                world -> groupsForWorld(groupNamesMap, world, currentSettings.defaultUngrouped()));
        var next = new ProfileOwnership.Policy(settings,
                world -> groupsForWorld(candidate, world, settings.defaultUngrouped()));
        var checkpoints = plugin.getServiceLocator().getService(PlayerInventoryCheckpoints.class);
        var transitions = plugin.getServiceLocator().getService(PlayerShareHandlingState.class);
        for (var player : Bukkit.getOnlinePlayers()) {
            checkOwners(current, next, player, checkpoints.activeOwner(player));
            String world = player.getWorld().getName();
            if (transitions.isTransitioning(player)) {
                // A game-mode event can have resolved its destination before Bukkit updates Player#getGameMode.
                for (var mode : GameMode.values()) {
                    checkOwners(current, next, player, new PlayerInventoryCheckpoints.Owner(world, mode));
                }
            } else {
                checkOwners(current, next, player, new PlayerInventoryCheckpoints.Owner(world, player.getGameMode()));
            }
        }
        checkpoints.checkQuitCustody((player, owner) -> checkOwners(current, next, player, owner));
    }

    private static void checkOwners(ProfileOwnership.Policy current, ProfileOwnership.Policy next,
                                    Player player, PlayerInventoryCheckpoints.Owner owner) {
        if (!SavedInventoryOwners.capture(current, player, owner.world(), owner.mode())
                .equals(SavedInventoryOwners.capture(next, player, owner.world(), owner.mode()))) {
            throw new GroupPolicyException("Inventory ownership would change for " + player.getName() + " in "
                    + owner.world() + ". Have affected players disconnect, wait for their saves, then retry during maintenance.");
        }
    }

    @Override
    public void updateGroup(WorldGroup group) {
        requirePrimaryThread();
        requireName(group.getName(), "groups." + group.getName());
        var document = copyConfig();
        var section = groupSection(document);
        var previous = groupNamesMap.get(key(group.getName()));
        if (previous != null) {
            section.set(previous.getName(), null);
        }
        // Write in the existing order so overlap precedence is preserved.
        var groups = new LinkedHashMap<>(groupNamesMap);
        groups.put(key(group.getName()), deserializeGroup(group.getName(), section.createSection(group.getName(), serialize(group))));
        commitEdit(document, groups);
        group.recalculateApplicableWorlds();
        group.recalculateApplicableShares();
    }

    @Override
    public boolean removeGroup(WorldGroup group) {
        requirePrimaryThread();
        var groups = new LinkedHashMap<>(groupNamesMap);
        var previous = groups.remove(key(group.getName()));
        if (previous == null) {
            return false;
        }
        var document = copyConfig();
        groupSection(document).set(previous.getName(), null);
        commitEdit(document, groups);
        return true;
    }

    private YamlConfiguration copyConfig() {
        var document = new YamlConfiguration();
        try {
            document.loadFromString(groupsConfig.saveToString());
        } catch (org.bukkit.configuration.InvalidConfigurationException impossible) {
            throw new GroupPolicyException("Could not copy the active groups.yml", impossible);
        }
        return document;
    }

    private static ConfigurationSection groupSection(YamlConfiguration document) {
        var section = document.getConfigurationSection("groups");
        return section == null ? document.createSection("groups") : section;
    }

    private void commitEdit(YamlConfiguration document, Map<String, WorldGroup> groups) {
        validateOwners(groups, inventoriesConfig.ownerSettings());
        // Keep YAML order in sync with the active order used for overlapping groups.
        var old = groupSection(document);
        var ordered = new LinkedHashMap<String, Object>();
        groups.values().forEach(group -> ordered.put(group.getName(), old.get(group.getName())));
        document.createSection("groups", ordered);
        try {
            save(document);
        } catch (IOException failure) {
            throw new GroupPolicyException("Could not save groups.yml: " + failure.getMessage(), failure);
        }
        publish(document, groups);
    }

    private void publish(YamlConfiguration document, Map<String, WorldGroup> groups) {
        groupsConfig = document;
        groupNamesMap = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(groups));
        profileContainerStoreProvider.clearCache();
        recalculateApplicableShares();
    }

    private void save(YamlConfiguration document) throws IOException {
        groupSection(document);
        document.setComments("groups", List.of("InventoryNexus world groups",
                "Use /inventorynexus group to edit groups.", "World names can be listed before those worlds are loaded."));
        var temp = Files.createTempFile(groupsFile.getParent(), "inventorynexus-groups-", ".tmp");
        try {
            document.save(temp.toFile());
            Files.move(temp, groupsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Map<String, Object> serialize(WorldGroup group) {
        var result = new LinkedHashMap<String, Object>();
        result.put("worlds", List.copyOf(group.getConfigWorlds()));
        if (!group.getShares().isEmpty()) {
            result.put("shares", group.getShares().toStringList());
        }
        if (!group.getDisabledShares().isEmpty()) {
            result.put("disabled-shares", group.getDisabledShares().toStringList());
        }
        group.getGamemodeShares().ifPresent(rules -> result.put("gamemode-shares", rules));
        if (group.getSpawnWorld() != null) {
            result.put("spawn", Map.of("world", group.getSpawnWorld(), "priority", group.getSpawnPriority().name()));
        }
        return result;
    }

    private static void requirePrimaryThread() {
        if (!Bukkit.isPrimaryThread()) {
            throw new GroupPolicyException("Group policy changes must run on the server thread.");
        }
    }
}
