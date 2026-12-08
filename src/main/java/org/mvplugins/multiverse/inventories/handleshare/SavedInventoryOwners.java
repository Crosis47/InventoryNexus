package org.mvplugins.multiverse.inventories.handleshare;

import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The inventory routes stored alongside the carried items in Minecraft player data. */
public record SavedInventoryOwners(Map<Sharable<?>, List<ProfileKey>> reads,
                                   Map<Sharable<?>, List<ProfileKey>> writes) {
    private static final List<Sharable<?>> INVENTORY = List.of(
            Sharables.INVENTORY, Sharables.ARMOR, Sharables.OFF_HAND, Sharables.ENDER_CHEST);

    public static SavedInventoryOwners capture(ProfileOwnership.Policy policy, Player player, String world, GameMode mode) {
        return new SavedInventoryOwners(inventoryOnly(policy.owners(player, world, mode, false)),
                inventoryOnly(policy.owners(player, world, mode, true)));
    }

    private static Map<Sharable<?>, List<ProfileKey>> inventoryOnly(Map<Sharable<?>, List<ProfileKey>> owners) {
        var result = new LinkedHashMap<Sharable<?>, List<ProfileKey>>();
        INVENTORY.forEach(share -> result.put(share, owners.getOrDefault(share, List.of())));
        return result;
    }

    public List<String> encode() {
        var result = new ArrayList<String>();
        encode(result, "read", reads);
        encode(result, "write", writes);
        return result;
    }

    private static void encode(List<String> result, String direction, Map<Sharable<?>, List<ProfileKey>> owners) {
        for (var share : INVENTORY) {
            for (var owner : owners.get(share)) {
                result.addAll(List.of(direction, share.getNames()[0], owner.getContainerType().name(),
                        owner.getDataName(), owner.getProfileType().getName()));
            }
        }
    }

    public static SavedInventoryOwners decode(List<String> data, Player player) {
        var reads = inventoryOnly(Map.of());
        var writes = inventoryOnly(Map.of());
        for (int index = 0; index < data.size(); index += 5) {
            var route = switch (data.get(index)) {
                case "read" -> reads;
                case "write" -> writes;
                default -> throw new IllegalArgumentException("Invalid saved inventory route");
            };
            String name = data.get(index + 1);
            var share = INVENTORY.stream().filter(value -> value.getNames()[0].equals(name)).findFirst().orElseThrow();
            var key = ProfileKey.of(ContainerType.valueOf(data.get(index + 2)), data.get(index + 3),
                    ProfileTypes.forName(data.get(index + 4)).get(), player);
            var keys = new ArrayList<>(route.get(share));
            keys.add(key);
            route.put(share, keys);
        }
        return new SavedInventoryOwners(reads, writes);
    }

    Shares changedReads(SavedInventoryOwners destination) {
        var changed = Sharables.noneOf();
        INVENTORY.stream().filter(share -> !java.util.Objects.equals(readOwner(share), destination.readOwner(share)))
                .forEach(changed::add);
        return changed;
    }

    public ProfileKey readOwner(Sharable<?> share) {
        return lastOwner(reads.getOrDefault(share, List.of()));
    }

    ProfileKey recoveryOwner(Sharable<?> share) {
        var owner = readOwner(share);
        return owner == null ? lastOwner(writes.get(share)) : owner;
    }

    private static ProfileKey lastOwner(List<ProfileKey> owners) {
        return owners.isEmpty() ? null : owners.getLast();
    }
}
