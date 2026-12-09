package org.mvplugins.multiverse.inventories.profile;

import org.bukkit.inventory.ItemStack;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.view.InventorySlots;
import org.mvplugins.multiverse.inventories.util.PlayerStats;

import java.util.Objects;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HexFormat;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** A slot-level compare-and-set for one share in one canonical owner. */
public record InventoryProfileChange(ProfileKey owner, Sharable<?> share, ItemStack[] before, ItemStack[] after) {
    public InventoryProfileChange {
        before = InventorySlots.copy(before, before.length);
        after = InventorySlots.copy(after, after.length);
    }

    public InventoryProfileChange withOwner(ProfileKey key) {
        return new InventoryProfileChange(key, share, before, after);
    }

    public Object merge(Object current) {
        boolean single = share == Sharables.OFF_HAND;
        var items = InventorySlots.copy(single ? new ItemStack[]{(ItemStack) current} : (ItemStack[]) current, before.length);
        for (int slot = 0; slot < items.length; slot++) {
            if (!Objects.equals(before[slot], after[slot])) {
                if (!Objects.equals(before[slot], items[slot])) {
                    throw conflict();
                }
                items[slot] = InventorySlots.copy(after[slot]);
            }
        }
        return single ? items[0] : items;
    }

    Map<Integer, String> expectedSlots() {
        var slots = new LinkedHashMap<Integer, String>();
        for (int slot = 0; slot < before.length; slot++) {
            if (!Objects.equals(before[slot], after[slot])) {
                slots.put(slot, fingerprint(before[slot]));
            }
        }
        return slots;
    }

    /** Applies only edited slots to native player data, including after an interrupted save. */
    public static Replay replay(Sharable<?> share, Object carried, Object stored, Map<Integer, String> expected) {
        boolean single = share == Sharables.OFF_HAND;
        int size = single ? 1 : share == Sharables.ARMOR ? PlayerStats.ARMOR_SIZE
                : share == Sharables.ENDER_CHEST ? PlayerStats.ENDER_CHEST_SIZE : PlayerStats.INVENTORY_SIZE;
        var current = InventorySlots.copy(single ? new ItemStack[]{(ItemStack) carried} : (ItemStack[]) carried, size);
        var desired = InventorySlots.copy(single ? new ItemStack[]{(ItemStack) stored} : (ItemStack[]) stored, size);
        boolean original = true;
        boolean applied = true;
        for (var entry : expected.entrySet()) {
            int slot = entry.getKey();
            original &= fingerprint(current[slot]).equals(entry.getValue());
            applied &= Objects.equals(current[slot], desired[slot]);
            current[slot] = desired[slot];
        }
        Object value = single ? current[0] : current;
        return new Replay(value, original, applied);
    }

    public record Replay(Object value, boolean original, boolean applied) { }

    private static String fingerprint(ItemStack item) {
        if (item == null) {
            return "-";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(item.serializeAsBytes()));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    static Map<ProfileKey, List<InventoryProfileChange>> byOwner(List<InventoryProfileChange> changes) {
        return changes.stream().collect(java.util.stream.Collectors.groupingBy(InventoryProfileChange::owner,
                LinkedHashMap::new, java.util.stream.Collectors.toList()));
    }

    static DatabaseState.ProfileEdit edit(ProfileKey owner, List<InventoryProfileChange> changes,
                                           Map<String, Object> previous) {
        var current = PlayerProfileJsonSerializer.deserialize(owner, previous);
        var patch = PlayerProfile.newProfile(owner);
        var values = new LinkedHashMap<>(previous);
        for (var change : changes) {
            patch.getData().put(change.share(), change.merge(current.get(change.share())));
            String field = change.share().getProfileEntry().fileTag();
            values.keySet().removeIf(field::equalsIgnoreCase);
        }
        values.putAll(PlayerProfileJsonSerializer.serialize(patch, Map.of()));
        return new DatabaseState.ProfileEdit(DatabaseState.Key.of(owner.scope(), owner.getProfileType().getName()),
                PlayerProfileJsonSerializer.encodeRecord(values));
    }

    public static Refused conflict() {
        return new Refused("Inventory or ownership changed. Reopen the editor and retry.");
    }

    public static final class Refused extends IllegalStateException {
        public Refused(String reason) {
            super(reason);
        }
    }

    public static String reloadToken(ProfileKey owner, Sharable<?> share) {
        var scope = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(owner.getDataName().getBytes(StandardCharsets.UTF_8));
        return share.getNames()[0] + ":" + owner.getContainerType() + ":" + owner.getProfileType().getName() + ":" + scope;
    }
}
