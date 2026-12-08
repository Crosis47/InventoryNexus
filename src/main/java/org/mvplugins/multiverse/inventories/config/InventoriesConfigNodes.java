package org.mvplugins.multiverse.inventories.config;

import org.mvplugins.multiverse.inventories.internal.config.node.ConfigHeaderNode;
import org.mvplugins.multiverse.inventories.internal.config.node.ConfigNode;
import org.mvplugins.multiverse.inventories.internal.config.node.ListConfigNode;
import org.mvplugins.multiverse.inventories.internal.config.node.Node;
import org.mvplugins.multiverse.inventories.internal.config.node.NodeGroup;
import org.mvplugins.multiverse.inventories.internal.config.node.serializer.NodeSerializer;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.mvplugins.multiverse.inventories.util.PlayerStats;

import java.util.ArrayList;
import java.util.List;

final class InventoriesConfigNodes {

    private final NodeGroup nodes = new NodeGroup();

    InventoriesConfigNodes() {
    }

    NodeGroup getNodes() {
        return nodes;
    }

    private <N extends Node> N node(N node) {
        nodes.add(node);
        return node;
    }

    final ConfigNode<String> storageType = node(ConfigNode.builder("storage.type", String.class)
            .comment("Profile backend. Change storage settings with the server stopped.")
            .comment("See docs/migration.md before selecting mariadb.")
            .defaultValue("json").hidden().build());
    final ConfigNode<String> storageSetup = node(ConfigNode.builder("storage.mariadb.setup", String.class)
            .comment("Use open, initialize for a fresh server, or import-json on a staging copy.")
            .defaultValue("open").hidden().build());
    final ConfigNode<String> storageHost = node(ConfigNode.builder("storage.mariadb.host", String.class)
            .defaultValue("localhost").hidden().build());
    final ConfigNode<Integer> storagePort = node(ConfigNode.builder("storage.mariadb.port", Integer.class)
            .defaultValue(3306).hidden().build());
    final ConfigNode<String> storageDatabase = node(ConfigNode.builder("storage.mariadb.database", String.class)
            .defaultValue("inventorynexus").hidden().build());
    final ConfigNode<String> storageUsername = node(ConfigNode.builder("storage.mariadb.username", String.class)
            .defaultValue("inventorynexus").hidden().build());
    final ConfigNode<String> storagePassword = node(ConfigNode.builder("storage.mariadb.password", String.class)
            .comment("Use ${ENVIRONMENT_VARIABLE} to read the password from the server environment.")
            .defaultValue("").hidden().build());
    final ConfigNode<String> storagePrefix = node(ConfigNode.builder("storage.mariadb.table-prefix", String.class)
            .comment("Set to '' to use unprefixed tables in a dedicated database.")
            .defaultValue("in_").hidden().build());
    final ConfigNode<Boolean> storageVerifyTls = node(ConfigNode.builder("storage.mariadb.verify-tls", Boolean.class)
            .defaultValue(true).hidden().build());
    final ConfigNode<Integer> storagePoolSize = node(ConfigNode.builder("storage.mariadb.pool-size", Integer.class)
            .defaultValue(4).hidden().build());
    final ConfigNode<Integer> storageConnectionTimeout = node(ConfigNode.builder("storage.mariadb.connection-timeout-ms", Integer.class)
            .defaultValue(5000).hidden().build());
    final ConfigNode<Integer> storageQueryTimeout = node(ConfigNode.builder("storage.mariadb.query-timeout-seconds", Integer.class)
            .defaultValue(5).hidden().build());
    final ConfigNode<Integer> storageQueueCapacity = node(ConfigNode.builder("storage.mariadb.queue-capacity", Integer.class)
            .defaultValue(256).hidden().build());

    final ConfigNode<Boolean> historyEnabled = node(ConfigNode.builder("history.enabled", Boolean.class)
            .comment("Enable inventory history for MariaDB. Change this setting with the server stopped.")
            .defaultValue(false).hidden().build());
    final ConfigNode<Integer> historyInterval = node(ConfigNode.builder("history.snapshot-interval-seconds", Integer.class)
            .comment("Set to 0 to keep event and manual snapshots only.")
            .defaultValue(30).hidden().build());
    final ConfigNode<Integer> historyRetention = node(ConfigNode.builder("history.retention.snapshot-hours", Integer.class)
            .defaultValue(48).hidden().build());
    final ConfigNode<Integer> historyCleanup = node(ConfigNode.builder("history.retention.cleanup-interval-minutes", Integer.class)
            .defaultValue(60).hidden().build());
    final ConfigNode<Boolean> historyWorldChange = historyTrigger("world-change");
    final ConfigNode<Boolean> historyGameMode = historyTrigger("gamemode-change");
    final ConfigNode<Boolean> historyDeath = historyTrigger("death");
    final ConfigNode<Boolean> historyDisconnect = historyTrigger("disconnect");
    final ConfigNode<Boolean> historyShutdown = historyTrigger("shutdown");
    final ConfigNode<Boolean> historyAdminEdit = historyTrigger("admin-edit");

    private ConfigNode<Boolean> historyTrigger(String trigger) {
        return node(ConfigNode.builder("history.triggers." + trigger, Boolean.class).defaultValue(true).hidden().build());
    }

    private final ConfigHeaderNode shareHandlingHeader = node(ConfigHeaderNode.builder("share-handling")
            .comment("InventoryNexus player profiles and inventory separation.")
            .comment("Derived from Multiverse-Inventories under the BSD 3-Clause License.")
            .comment("Reload file edits with /inventorynexus reload.")
            .build());

    final ConfigNode<Boolean> enableBypassPermissions = node(ConfigNode.builder("share-handling.enable-bypass-permissions", Boolean.class)
            .comment("If this is set to true, it will enable bypass permissions (Check the wiki for more info.)")
            .defaultValue(false)
            .name("enable-bypass")
            .build());

    final ConfigNode<Boolean> enableGamemodeShareHandling = node(ConfigNode.builder("share-handling.enable-gamemode-share-handling", Boolean.class)
            .comment("")
            .comment("If this is set to true, players will have different inventories/stats for each game mode.")
            .comment("Please note that old data migrated to the version that has this feature will have their data copied for both game modes.")
            .defaultValue(false)
            .name("enable-gamemode-share-handling")
            .build());

    final ListConfigNode<String> gamemodeShares = node(ListConfigNode.listBuilder("share-handling.gamemode-shares", String.class)
            .comment("")
            .comment("Sharables listed here use the same values across game modes within their world or group.")
            .comment("Example: [last_location]. An empty list keeps all enabled sharables mode-specific.")
            .comment("Group gamemode-shares override this list. Optional shares still need to be active.")
            .defaultValue(List.of())
            .name("gamemode-shares")
            .build());

    final ConfigNode<Boolean> defaultUngroupedWorlds = node(ConfigNode.builder("share-handling.default-ungrouped-worlds", Boolean.class)
            .comment("")
            .comment("If set to true, any world not listed in a group will automatically be assigned to the 'default' group!")
            .defaultValue(false)
            .name("default-ungrouped-worlds")
            .build());

    final ConfigNode<Boolean> useOptionalsForUngroupedWorlds = node(ConfigNode.builder("share-handling.use-optionals-for-ungrouped-worlds", Boolean.class)
            .comment("")
            .comment("When set to true, optional shares WILL be utilized in cases where a group does not cover their uses for a world.")
            .comment("An example of this in action would be an ungrouped world using last_location. When this is true, players will return to their last location in that world.")
            .comment("When set to false, optional shares WILL NOT be utilized in these cases, effectively disabling it for ungrouped worlds.")
            .defaultValue(true)
            .name("use-optionals-for-ungrouped-worlds")
            .build());

    final ConfigNode<Shares> activeOptionalShares = node(ConfigNode.builder("share-handling.active-optional-shares", Shares.class)
            .comment("")
            .comment("You must specify optional shares you wish to use here or they will be ignored.")
            .comment("Built-in optional shares are: \"economy\" and \"last_location\".")
            .defaultValue(Sharables.noneOf())
            .hidden()
            .serializer(new NodeSerializer<>() {
                @Override
                public Shares deserialize(Object o, Class<Shares> aClass) {
                    // Legacy configurations can specify a single share as a scalar.
                    List<?> rules = o instanceof List<?> list ? list : List.of(o);
                    InventoriesConfig.validateShareRules("share-handling.active-optional-shares", rules);
                    var names = rules.stream().map(value -> value.toString().strip().toLowerCase(java.util.Locale.ROOT)).toList();
                    var result = Sharables.fromList(names);
                    result.removeAll(Sharables.negativeFromList(names));
                    return result;
                }

                @Override
                public Object serialize(Shares sharables, Class<Shares> aClass) {
                    return sharables.toStringList();
                }
            })
            .onSetValue((oldValue, newValue) -> Sharables.recalculateEnabledShares())
            .build());

    private final ConfigHeaderNode sharablesHeader = node(ConfigHeaderNode.builder("sharables")
            .comment("")
            .comment("")
            .build());

    final ConfigNode<Boolean> validateBedAnchorRespawnLocation = node(ConfigNode.builder("sharables.validate-bed-anchor-respawn-location", Boolean.class)
            .comment("When enabled, we will validate the bed/anchor respawn location on group/world change.")
            .comment("The validation checks if the bed/anchor block still exists at the saved location and is usable.")
            .comment("When the validation fails, the respawn location will be cleared and default world spawn will be used instead.")
            .comment("Disable this if you don't want validation, or you want another plugin to handle respawn logic.")
            .defaultValue(true)
            .name("validate-bed-anchor-respawn-location")
            .build());

    final ConfigNode<Boolean> resetLastLocationOnDeath = node(ConfigNode.builder("sharables.reset-last-location-on-death", Boolean.class)
            .comment("")
            .comment("When set to true, the last location of the player will be reset when they die.")
            .comment("This is useful if they respawn in a different world and you do not want them to return to their death location.")
            .defaultValue(false)
            .name("reset-last-location-on-death")
            .build());

    final ConfigNode<Boolean> applyLastLocationForAllTeleports = node(ConfigNode.builder("sharables.apply-last-location-for-all-teleports", Boolean.class)
            .comment("")
            .comment("When enabled, the last location of the player will be applied for any teleportation.")
            .comment("This is useful as you want to use the last location for any teleportation, such as the warp system.")
            .comment("When disabled, you can only use `/mv tp ll:worldname` to teleport to the player's last location.")
            .defaultValue(true)
            .name("apply-last-location-for-all-teleports")
            .build());

    final ConfigNode<Boolean> useByteSerializationForInventoryData = node(ConfigNode.builder("sharables.use-byte-serialization-for-inventory-data", Boolean.class)
            .comment("")
            .comment("When enabled, we will use paper's improved byte serialization for inventory data.")
            .comment("When disabled, we will use the legacy configuration serialization method.")
            .comment("!!!!!BIG NOTE:")
            .comment("  This option is only applicable on PAPERMC.")
            .comment("  Once you enable this option, you cannot change your server software back to SPIGOT.")
            .comment("------------")
            .comment("Byte serialization will use minecraft's NBT format. NBT is safer for data migrations as it will use the built in ")
            .comment("data converter instead of bukkits dangerous serialization system. This will fix various issues with the inventory data")
            .comment("such as Skulker Box data loss, equip-sound crash, FoodEffect error, and more.")
            .defaultValue(false)
            .name("use-byte-serialization-for-inventory-data")
            .build());

    private final ConfigHeaderNode performanceHeader = node(ConfigHeaderNode.builder("performance")
            .comment("")
            .comment("")
            .build());

    final ConfigNode<Boolean> applyPlayerdataOnJoin = node(ConfigNode.builder("performance.apply-playerdata-on-join", Boolean.class)
            .comment("Minecraft will already load the most up-to-date player data and this option will generally be redundant.")
            .comment("The only possible edge case uses is if you have a need to always modify the mvinv playerdata while the player is offline.")
            .defaultValue(false)
            .name("apply-playerdata-on-join")
            .build());

    final ConfigNode<Integer> inventoryCheckpointInterval = node(ConfigNode.builder("performance.inventory-checkpoint-interval-seconds", Integer.class)
            .comment("Save changed inventories to Minecraft player data at this interval during play.")
            .comment("The default of 300 seconds matches vanilla's five-minute autosave interval at 20 TPS.")
            .comment("Set to 0 to disable the additional player data checkpoints.")
            .defaultValue(300)
            .hidden()
            .build());

    final ConfigNode<Boolean> alwaysWriteWorldProfile = node(ConfigNode.builder("performance.always-write-world-profile", Boolean.class)
            .comment("")
            .comment("By default, even when the group shares all or going to a world within the same group, the world profile will still be written to disk.")
            .comment("This will ensure that the world profile is always up-to-date, so when removing the world from the group, it will not be missing data.")
            .comment("However, if you are certain that your world will always be in a group, you can set this to false to slightly improve performance.")
            .defaultValue(true)
            .name("always-write-world-profile")
            .build());

    private final ConfigHeaderNode preloadHeader = node(ConfigHeaderNode.builder("performance.preload-data-on-join")
            .comment("")
            .comment("Pre-loads player data into caches when joining the server.")
            .comment("This will reduce the load time on first teleport to the world/group, with the cost of increased memory usage and join time.")
            .build());

    final ListConfigNode<String> preloadDataOnJoinWorlds = node(ListConfigNode.listBuilder("performance.preload-data-on-join.worlds", String.class)
            .defaultValue(ArrayList::new)
            .name("preload-data-on-join-worlds")
            .build());

    final ListConfigNode<String> preloadDataOnJoinGroups = node(ListConfigNode.listBuilder("performance.preload-data-on-join.groups", String.class)
            .defaultValue(ArrayList::new)
            .name("preload-data-on-join-groups")
            .build());

    private final ConfigHeaderNode cacheHeader = node(ConfigHeaderNode.builder("performance.cache")
            .comment("")
            .comment("NOTE: Cache options require a server restart to take effect.")
            .build());

    final ConfigNode<Integer> playerFileCacheSize = node(ConfigNode.builder("performance.cache.player-file-cache-size", Integer.class)
            .defaultValue(2000)
            .name("player-file-cache-size")
            .build());

    final ConfigNode<Integer> playerFileCacheExpiry = node(ConfigNode.builder("performance.cache.player-file-cache-expiry", Integer.class)
            .defaultValue(60)
            .name("player-file-cache-expiry")
            .build());

    final ConfigNode<Integer> playerProfileCacheSize = node(ConfigNode.builder("performance.cache.player-profile-cache-size", Integer.class)
            .defaultValue(6000)
            .name("player-profile-cache-size")
            .build());

    final ConfigNode<Integer> playerProfileCacheExpiry = node(ConfigNode.builder("performance.cache.player-profile-cache-expiry", Integer.class)
            .defaultValue(60)
            .name("player-profile-cache-expiry")
            .build());

    final ConfigNode<Integer> globalProfileCacheSize = node(ConfigNode.builder("performance.cache.global-profile-cache-size", Integer.class)
            .defaultValue(500)
            .name("global-profile-cache-size")
            .build());

    final ConfigNode<Integer> globalProfileCacheExpiry = node(ConfigNode.builder("performance.cache.global-profile-cache-expiry", Integer.class)
            .defaultValue(60)
            .name("global-profile-cache-expiry")
            .build());

    private final ConfigHeaderNode miscHeader = node(ConfigHeaderNode.builder("misc")
            .comment("")
            .comment("")
            .build());

    final ConfigNode<Boolean> registerPapiHook = node(ConfigNode.builder("misc.register-papi-hook", Boolean.class)
            .comment("This config option defines whether InventoryNexus should register the PlaceholderAPI hook.")
            .comment("This only applies if PlaceholderAPI is installed.")
            .defaultValue(true)
            .name("register-papi-hook")
            .build());

    private final ConfigHeaderNode maxItemsSizeHeader = node(ConfigHeaderNode.builder("misc.max-items-size")
            .comment("")
            .comment("These are the maximum sizes for each inventory type. You should not change these values unless")
            .comment("you have a plugin or feature that changes the size of these inventories.")
            .comment("-------")
            .comment("Changing these values without a plugin or feature that increases the size of these inventories")
            .comment("may result in errors and loss of items when switching worlds/groups. This config option is merely")
            .comment("to resolve compatibility issues with other plugins/features that alter inventory sizes.")
            .comment("-------")
            .comment("One notable example is if you used purpur's config option to increase ender chest size.")
            .build());

    final ConfigNode<Integer> maxInventoryItemsSize = node(ConfigNode.builder("misc.max-items-size.inventory", Integer.class)
            .defaultValue(PlayerStats.INVENTORY_SIZE)
            .name("max-player-inventory-size")
            .build());

    final ConfigNode<Integer> maxEnderChestItemsSize = node(ConfigNode.builder("misc.max-items-size.ender-chest", Integer.class)
            .defaultValue(PlayerStats.ENDER_CHEST_SIZE)
            .name("max-ender-chest-size")
            .build());

    final ConfigNode<Integer> maxArmorItemsSize = node(ConfigNode.builder("misc.max-items-size.armor", Integer.class)
            .defaultValue(PlayerStats.ARMOR_SIZE)
            .name("max-inventory-title-length")
            .build());

    private final ConfigHeaderNode integrationsHeader = node(ConfigHeaderNode.builder("integrations")
            .comment("")
            .comment("Optional plugins integrate when installed and enabled. Restart to apply changes.")
            .build());

    final ConfigNode<Boolean> integrateMultiverse = integrationToggle("multiverse");
    final ConfigNode<Boolean> integrateLuckPerms = integrationToggle("luckperms");
    final ConfigNode<Boolean> integratePlaceholderApi = integrationToggle("placeholderapi");
    final ConfigNode<Boolean> integrateVault = integrationToggle("vault");

    final ConfigNode<Boolean> registerMultiverseLastLocation = node(ConfigNode
            .builder("integrations.multiverse.register-last-location-destination", Boolean.class)
            .comment("Register the ll: destination with Multiverse-Core.")
            .defaultValue(true)
            .build());

    final ConfigNode<Boolean> coordinateMultiverseGameMode = node(ConfigNode
            .builder("integrations.multiverse.coordinate-world-gamemode", Boolean.class)
            .comment("Apply Multiverse game-mode enforcement before InventoryNexus reads the destination inventory.")
            .defaultValue(true)
            .build());

    private ConfigNode<Boolean> integrationToggle(String name) {
        return node(ConfigNode.builder("integrations." + name + ".enabled", Boolean.class)
                .defaultValue(true)
                .name("integration-" + name)
                .build());
    }

    final ConfigNode<Boolean> firstRun = node(ConfigNode.builder("first-run", Boolean.class)
            .comment("")
            .comment("")
            .comment("Do not edit the following values!!!!!")
            .defaultValue(true)
            .hidden()
            .build());

    final ConfigNode<Double> version = node(ConfigNode.builder("version", Double.class)
            .defaultValue(0.0)
            .hidden()
            .build());
}
