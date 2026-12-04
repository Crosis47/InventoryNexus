package org.mvplugins.multiverse.inventories.profile.key;

import org.bukkit.OfflinePlayer;

import java.util.Objects;

/** All profile types for one player in a world or world group. The player name is metadata. */
public record ProfileScope(ContainerKey container, GlobalProfileKey player) {

    public ProfileScope {
        Objects.requireNonNull(container, "container");
        Objects.requireNonNull(player, "player");
        player = GlobalProfileKey.of(player.getPlayerUUID(), player.getPlayerName());
    }

    public static ProfileScope of(ContainerType type, String name, GlobalProfileKey player) {
        return new ProfileScope(ContainerKey.create(type, name), player);
    }

    public static ProfileScope of(ContainerType type, String name, OfflinePlayer player) {
        return of(type, name, GlobalProfileKey.of(player));
    }

    public ProfileScope forContainer(ContainerKey target) {
        return new ProfileScope(target, player);
    }

    public ProfileKey forProfileType(ProfileType type) {
        return ProfileKey.of(container.getContainerType(), container.getDataName(), type, player);
    }
}
