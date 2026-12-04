package org.mvplugins.multiverse.inventories.util;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;
import io.vavr.control.Try;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;

import java.util.Base64;

public final class ItemStackConverter {

    private final static boolean hasByteSerializeSupport;

    static {
        hasByteSerializeSupport = Try.run(() -> ItemStack.class.getMethod("deserializeBytes", byte[].class))
                .map(ignore -> true)
                .recover(ignore -> false)
                .getOrElse(false);
    }

    private static InventoriesConfig config = null;

    public static void init(MultiverseInventories plugin) {
        config = plugin.getServiceLocator().getService(InventoriesConfig.class);
    }

    public static boolean isEmptyItemStack(@Nullable ItemStack itemStack) {
        return itemStack == null || itemStack.getType() == Material.AIR || itemStack.getAmount() == 0;
    }

    @Nullable
    public static ItemStack deserialize(Object obj) {
        if (obj instanceof ItemStack itemStack) {
            // Already handled by ConfigurationSerialization
            return itemStack;
        }
        if (hasByteSerializeSupport && obj instanceof String string) {
            byte[] bytes = Base64.getDecoder().decode(string);
            return ItemStack.deserializeBytes(bytes);
        }
        if (obj == null) {
            return null;
        }
        throw new IllegalArgumentException("Unsupported stored item representation: " + obj.getClass().getSimpleName());
    }

    @Nullable
    public static Object serialize(ItemStack itemStack) {
        if (isEmptyItemStack(itemStack)) {
            return null;
        }
        if (config == null || !config.getUseByteSerializationForInventoryData() || !hasByteSerializeSupport) {
            // let ConfigurationSerialization handle it
            return itemStack;
        }
        return Base64.getEncoder().encodeToString(itemStack.serializeAsBytes());
    }

    public static boolean hasByteSerializeSupport() {
        return hasByteSerializeSupport;
    }

    private ItemStackConverter() {
        throw new IllegalStateException();
    }
}
