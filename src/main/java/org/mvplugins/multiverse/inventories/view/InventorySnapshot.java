package org.mvplugins.multiverse.inventories.view;

import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.Map;
import java.util.UUID;

/** The identity, routes and items represented by a loaded GUI. */
public record InventorySnapshot(UUID target, String world, ProfileType type, Map<Sharable<?>, ProfileKey> owners,
                                Map<Sharable<?>, ProfileKey> liveOwners, Player session,
                                PlayerInventoryCheckpoints.Owner active, PlayerInventoryCheckpoints.Owner physical,
                                boolean directLive, PlayerInventoryData data, ProfileKey selectedProfile) {
    public InventorySnapshot(UUID target, String world, ProfileType type, Map<Sharable<?>, ProfileKey> owners,
                             Map<Sharable<?>, ProfileKey> liveOwners, Player session,
                             PlayerInventoryCheckpoints.Owner active, PlayerInventoryCheckpoints.Owner physical,
                             boolean directLive, PlayerInventoryData data) {
        this(target, world, type, owners, liveOwners, session, active, physical, directLive, data, null);
    }
}
