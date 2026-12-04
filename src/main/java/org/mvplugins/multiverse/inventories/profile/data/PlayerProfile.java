package org.mvplugins.multiverse.inventories.profile.data;

import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Contains all the world/group specific data for a player.
 */
public final class PlayerProfile extends ProfileDataSnapshot {

    public static PlayerProfile newProfile(ProfileKey profileKey) {
        return new PlayerProfile(
                profileKey.getContainerType(),
                profileKey.getDataName(),
                profileKey.getProfileType(),
                profileKey.getPlayerUUID(),
                profileKey.getPlayerName()
        );
    }

    private final ContainerType containerType;
    private final String containerName;
    private final ProfileType profileType;
    private final UUID playerUUID;
    private final String playerName;

    private PlayerProfile(ContainerType containerType, String containerName, ProfileType profileType, UUID playerUUID, String playerName) {
        super();
        this.containerType = containerType;
        this.profileType = profileType;
        this.containerName = containerName;
        this.playerUUID = playerUUID;
        this.playerName = playerName;
    }

    /**
     * @return The container type of profile, a group or world.
     */
    public ContainerType getContainerType() {
        return this.containerType;
    }

    /**
     * @return The name of the container, world or group, containing this profile.
     */
    public String getContainerName() {
        return this.containerName;
    }

    /**
     * @return the Player uuid associated with this profile.
     */
    public UUID getPlayerUUID() {
        return this.playerUUID;
    }

    /**
     * @return the Player name associated with this profile.
     */
    public String getPlayerName() {
        return this.playerName;
    }

    /**
     * @return The type of profile this object represents.
     */
    public ProfileType getProfileType() {
        return this.profileType;
    }

    public PlayerProfile clone() {
        return (PlayerProfile) super.clone();
    }

    /** Detaches built-in mutable sharables from working state for an asynchronous write. */
    public PlayerProfile snapshotForStorage() {
        PlayerProfile snapshot = clone();
        snapshot.getData().replaceAll((share, value) -> copyValue(value));
        return snapshot;
    }

    private static Object copyValue(Object value) {
        return switch (value) {
            case ItemStack item -> item.clone();
            case Location location -> location.clone();
            case Object[] array -> {
                Object[] copy = array.clone();
                for (int i = 0; i < copy.length; i++) {
                    copy[i] = copyValue(copy[i]);
                }
                yield copy;
            }
            case Map<?, ?> map -> {
                var copy = new LinkedHashMap<>();
                map.forEach((key, entry) -> copy.put(key, copyValue(entry)));
                yield copy;
            }
            case List<?> list -> {
                var copy = new ArrayList<>(list.size());
                list.forEach(entry -> copy.add(copyValue(entry)));
                yield copy;
            }
            case null, default -> value;
        };
    }

    @Override
    public String toString() {
        return "PlayerProfile{" +
                "playerUUID=" + playerUUID +
                ", playerName='" + playerName + '\'' +
                ", containerType=" + containerType +
                ", containerName='" + containerName + '\'' +
                ", profileType=" + profileType +
                '}';
    }
}
