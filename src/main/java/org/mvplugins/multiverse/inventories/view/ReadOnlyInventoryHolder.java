package org.mvplugins.multiverse.inventories.view;

import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.function.BiConsumer;

/**
 * A custom InventoryHolder that serves as a marker for read-only inventories.
 * Inventories created with this holder will have their interactions cancelled by the InventoryViewListener.
 *
 * @since 5.2
 */
@ApiStatus.Experimental
@ApiStatus.AvailableSince("5.2")
public final class ReadOnlyInventoryHolder implements InventoryHolder {

    private final BiConsumer<Player, Integer> navigation;

    public ReadOnlyInventoryHolder() {
        this(null);
    }

    public ReadOnlyInventoryHolder(BiConsumer<Player, Integer> navigation) {
        this.navigation = navigation;
    }

    public boolean isInteractive() {
        return navigation != null;
    }

    public void navigate(Player viewer, int slot) {
        if (navigation != null) {
            navigation.accept(viewer, slot);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public @NotNull Inventory getInventory() {
        // This method is required by the interface but is not directly used for the marker purpose.
        // Throwing UnsupportedOperationException clearly indicates it's not meant to be called.
        throw new UnsupportedOperationException("ReadOnlyInventoryHolder does not provide an Inventory directly.");
    }
}
