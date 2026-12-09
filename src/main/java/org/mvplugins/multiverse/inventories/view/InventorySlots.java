package org.mvplugins.multiverse.inventories.view;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.mvplugins.multiverse.inventories.profile.InventoryProfileChange;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Detached item slots in Bukkit storage and equipment order. */
public record InventorySlots(ItemStack[] contents, ItemStack[] armor, ItemStack offHand) {
    public static final List<Sharable<?>> SHARES = List.of(Sharables.INVENTORY, Sharables.ARMOR, Sharables.OFF_HAND);

    public InventorySlots {
        contents = copy(contents, 36);
        armor = copy(armor, 4);
        offHand = copy(offHand);
    }

    public static InventorySlots of(PlayerInventoryData data) {
        return new InventorySlots(data.contents, data.armor, data.offHand);
    }

    public static ItemStack copy(ItemStack item) {
        return item == null || item.isEmpty() ? null : item.clone();
    }

    public static ItemStack[] copy(ItemStack[] items, int size) {
        var result = items == null ? new ItemStack[size] : Arrays.copyOf(items, size);
        Arrays.setAll(result, index -> copy(result[index]));
        return result;
    }

    static Sharable<?> shareForSlot(int slot) {
        if (slot < 36) return Sharables.INVENTORY;
        if (slot < 40) return Sharables.ARMOR;
        return Sharables.OFF_HAND;
    }

    List<InventoryProfileChange> changes(InventorySlots revised, Map<Sharable<?>, ProfileKey> owners) {
        var changes = new ArrayList<InventoryProfileChange>();
        for (var share : SHARES) {
            var before = items(share);
            var after = revised.items(share);
            if (!Arrays.equals(before, after)) {
                var owner = owners.get(share);
                if (owner == null) {
                    throw InventoryProfileChange.conflict();
                }
                changes.add(new InventoryProfileChange(owner, share, before, after));
            }
        }
        return List.copyOf(changes);
    }

    static Object read(Player player, Sharable<?> share) {
        var inventory = player.getInventory();
        if (share == Sharables.INVENTORY) return copy(inventory.getStorageContents(), 36);
        if (share == Sharables.ARMOR) return copy(inventory.getArmorContents(), 4);
        return copy(inventory.getItemInOffHand());
    }

    static void write(Player player, Sharable<?> share, Object value) {
        var inventory = player.getInventory();
        if (share == Sharables.INVENTORY) inventory.setStorageContents((ItemStack[]) value);
        else if (share == Sharables.ARMOR) inventory.setArmorContents((ItemStack[]) value);
        else inventory.setItemInOffHand((ItemStack) value);
    }

    private ItemStack[] items(Sharable<?> share) {
        if (share == Sharables.INVENTORY) return contents;
        if (share == Sharables.ARMOR) return armor;
        return new ItemStack[]{offHand};
    }
}
