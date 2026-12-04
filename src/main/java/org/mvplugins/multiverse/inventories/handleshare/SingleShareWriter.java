package org.mvplugins.multiverse.inventories.handleshare;

import com.dumptruckman.minecraft.util.Logging;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Write a single share to the relevant world and group profiles.
 *
 * @param <T>   The sharable type.
 */
public final class SingleShareWriter<T> {

    public static <T> SingleShareWriter<T> of(MultiverseInventories inventories, Player player, Sharable<T> sharable) {
        return new SingleShareWriter<>(inventories, player, player.getWorld().getName(), ProfileTypes.forPlayer(player), sharable);
    }

    public static <T> SingleShareWriter<T> of(MultiverseInventories inventories, OfflinePlayer player, String worldName, ProfileType profileType, Sharable<T> sharable) {
        return new SingleShareWriter<>(inventories, player, worldName, profileType, sharable);
    }

    private final MultiverseInventories inventories;
    private final OfflinePlayer player;
    private final String worldName;
    private final ProfileType profileType;
    private final Sharable<T> sharable;
    private final ProfileDataSource profileDataSource;

    private SingleShareWriter(MultiverseInventories inventories, OfflinePlayer player, String worldName, ProfileType profileType, Sharable<T> sharable) {
        this.inventories = inventories;
        this.player = player;
        this.worldName = worldName;
        this.profileType = profileType;
        this.sharable = sharable;
        this.profileDataSource = inventories.getServiceLocator().getService(ProfileDataSource.class);
    }

    public void write(T value) {
        write(value, false);
    }

    public CompletableFuture<Void> write(T value, boolean save) {
        return write(value, save, false);
    }

    public CompletableFuture<Void> writeModeDeparture(T value) {
        return write(value, false, true);
    }

    private CompletableFuture<Void> write(T value, boolean save, boolean modeOnly) {
        var locator = inventories.getServiceLocator();
        var config = locator.getService(InventoriesConfig.class);
        var groups = locator.getService(WorldGroupManager.class).getGroupsForWorld(worldName);
        if (sharable.isOptional() && (!config.getActiveOptionalShares().contains(sharable)
                || (groups.isEmpty() && !config.getUseOptionalsForUngroupedWorlds()))) {
            return CompletableFuture.completedFuture(null);
        }
        var ownership = locator.getService(ProfileOwnership.class);
        var keys = new ArrayList<ProfileKey>();
        boolean commonGroupOwner = false;
        for (var group : groups) {
            if (group.getApplicableShares().contains(sharable)) {
                var key = group.getGroupProfileContainer().getProfileKey(profileType, player);
                if (modeOnly && ownership.sharedInAllModes(key).contains(sharable)) {
                    commonGroupOwner = true;
                } else {
                    keys.add(ownership.resolve(key, sharable));
                }
            }
        }
        var worldKey = ProfileKey.of(ContainerType.WORLD, worldName, profileType, player);
        if (!modeOnly || (!commonGroupOwner && !ownership.sharedInAllModes(worldKey).contains(sharable))) {
            keys.add(ownership.resolve(worldKey, sharable));
        }
        return CompletableFuture.allOf(keys.stream().distinct()
                .map(key -> profileDataSource.getPlayerProfile(key).thenCompose(profile -> writeNewValueToProfile(profile, value, save)))
                .toArray(CompletableFuture[]::new));
    }

    private CompletableFuture<Void> writeNewValueToProfile(PlayerProfile profile, T value, boolean save) {
        if (Objects.equals(profile.get(sharable), value)) {
            return CompletableFuture.completedFuture(null);
        }
        Logging.finest("Writing %s value: %s for profile %s", sharable, value, profile);
        profile.set(sharable, value);
        if (save) {
            return profileDataSource.updatePlayerProfile(profile);
        }
        return CompletableFuture.completedFuture(null);
    }
}
