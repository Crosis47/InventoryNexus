package org.mvplugins.multiverse.inventories.view;

import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.util.PlayerStats;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Holds a detached editor draft until the changes are committed. */
@ApiStatus.Experimental
@ApiStatus.AvailableSince("5.2")
public final class ModifiableInventoryHolder implements InventoryHolder {
    private static final int LESS_ONE = 47;
    private static final int SELECTION = 48;
    private static final int MORE_ONE = 49;
    private static final int REMOVE = 51;
    private static final int CATALOG = 52;
    private static final int ENDER_CHEST_START = 41;

    private final OfflinePlayer targetPlayer;
    private final String worldName;
    private final ProfileType profileType;
    private final Player editor;
    private final InventorySnapshot snapshot;
    private final Runnable back;
    private final InventorySlots original;
    private final ItemStack[] draft;
    private int moveSlot = -1;
    private int quantitySlot = -1;
    private ItemStack catalogItem;
    private CreativeItemCatalog catalog;
    private ItemStack[] editorContents;
    private ItemStack[] mainContents;
    private boolean closed;

    @ApiStatus.AvailableSince("5.2")
    public ModifiableInventoryHolder(@NotNull OfflinePlayer targetPlayer, @NotNull String worldName,
                                     @NotNull ProfileType profileType) {
        this(targetPlayer, worldName, profileType, null, null, null);
    }

    ModifiableInventoryHolder(OfflinePlayer target, Player editor, InventorySnapshot snapshot) {
        this(target, editor, snapshot, null);
    }

    ModifiableInventoryHolder(OfflinePlayer target, Player editor, InventorySnapshot snapshot, Runnable back) {
        this(target, snapshot.world(), snapshot.type(), editor, snapshot, back);
    }

    private ModifiableInventoryHolder(OfflinePlayer target, String world, ProfileType type,
                                      Player editor, InventorySnapshot snapshot, Runnable back) {
        targetPlayer = target;
        worldName = world;
        profileType = type;
        this.editor = editor;
        this.snapshot = snapshot;
        this.back = back;
        original = snapshot == null ? null : InventorySlots.of(snapshot.data());
        draft = original == null ? null : new ItemStack[ENDER_CHEST_START + PlayerStats.ENDER_CHEST_SIZE];
        if (draft != null) {
            System.arraycopy(original.contents(), 0, draft, 0, 36);
            for (int slot = 36; slot < 40; slot++) {
                draft[slot] = original.armor()[39 - slot];
            }
            draft[40] = original.offHand();
            if (original.enderChest() != null) {
                System.arraycopy(original.enderChest(), 0, draft, ENDER_CHEST_START, PlayerStats.ENDER_CHEST_SIZE);
            }
        }
    }

    public void click(Player viewer, Inventory top, int slot, InventoryGUIHelper gui) {
        click(viewer, top, slot, false, gui);
    }

    /** Applies editing clicks to the draft without moving items through the viewer's real cursor. */
    public void click(Player viewer, Inventory top, int slot, boolean rightClick, InventoryGUIHelper gui) {
        if (viewer != editor || closed || snapshot == null || slot < 0 || slot >= top.getSize()
                || !InventoryCommands.canUse(viewer, InventoryCommands.MODIFY_PERMISSION)) {
            return;
        }

        if (editorContents != null) {
            clickCatalog(top, slot, rightClick, gui);
            return;
        }
        if (slot >= LESS_ONE) {
            clickControls(top, slot, rightClick, gui);
            return;
        }
        boolean showingChest = mainContents != null;
        if (slot >= (showingChest ? PlayerStats.ENDER_CHEST_SIZE : ENDER_CHEST_START)) {
            return;
        }
        slot += showingChest ? ENDER_CHEST_START : 0;
        if (!canEditSlot(slot)) {
            viewer.sendActionBar(Component.text("This slot is read-only."));
            return;
        }
        if (rightClick && catalogItem == null) {
            moveSlot = -1;
            quantitySlot = draft[slot] != null ? slot : -1;
            showControls(top, gui);
        } else if (catalogItem != null) {
            placeCatalogItem(viewer, top, slot, rightClick, gui);
        } else {
            moveItem(viewer, top, slot, gui);
        }
    }

    private void moveItem(Player viewer, Inventory top, int slot, InventoryGUIHelper gui) {
        if (quantitySlot >= 0) {
            quantitySlot = -1;
            showControls(top, gui);
        }
        if (moveSlot < 0) {
            if (draft[slot] != null) {
                moveSlot = slot;
                viewer.sendActionBar(Component.text("Choose a target slot."));
            }
            return;
        }
        int from = moveSlot;
        moveSlot = -1;
        if (from == slot) {
            return;
        }
        if (snapshot.selectedProfile() != null && !canMoveWithinProfile(from, slot)) {
            viewer.sendMessage("Choose two slots owned by the same live or stored inventory.");
            return;
        }
        var moving = draft[from];
        var displaced = draft[slot];
        if (!canMoveToSlot(gui, moving, slot) || (displaced != null && !canMoveToSlot(gui, displaced, from))) {
            viewer.sendMessage("That item cannot be moved into the selected equipment slot.");
            return;
        }
        draft[slot] = moving;
        draft[from] = displaced;
        display(top, slot, gui);
        display(top, from, gui);
    }

    private void clickControls(Inventory top, int slot, boolean rightClick, InventoryGUIHelper gui) {
        if (slot == InventoryCommands.INVENTORY_TAB && snapshot.owners().containsKey(Sharables.ENDER_CHEST)) {
            toggleEnderChest(top, gui);
            return;
        }
        if (slot == CATALOG) {
            clearSelection();
            catalog = new CreativeItemCatalog();
            editorContents = top.getContents();
            catalog.show(top, gui);
            return;
        }
        if (slot == SELECTION) {
            clearSelection();
        } else if (quantitySlot >= 0) {
            changeQuantity(top, slot, rightClick, gui);
        }
        showControls(top, gui);
    }

    private void clearSelection() {
        moveSlot = -1;
        quantitySlot = -1;
        catalogItem = null;
    }

    private void clickCatalog(Inventory top, int slot, boolean rightClick, InventoryGUIHelper gui) {
        if (slot != CreativeItemCatalog.RETURN_TO_EDITOR) {
            var material = catalog.select(top, slot, gui);
            if (material == null) {
                return;
            }
            catalogItem = ItemStack.of(material);
            if (!rightClick) {
                catalogItem.setAmount(stackLimit(catalogItem, mainContents == null ? 0 : ENDER_CHEST_START));
            }
        }
        top.setContents(editorContents);
        editorContents = null;
        catalog = null;
        showControls(top, gui);
    }

    private void placeCatalogItem(Player viewer, Inventory top, int slot, boolean rightClick, InventoryGUIHelper gui) {
        if (!isValidItemForSlot(gui, catalogItem, slot)) {
            viewer.sendMessage("That item cannot go in the selected slot.");
            return;
        }
        var current = draft[slot];
        if (current != null && !current.isSimilar(catalogItem)) {
            viewer.sendMessage("Choose an empty slot or a matching stack.");
            return;
        }
        int before = current == null ? 0 : current.getAmount();
        int added = Math.min(rightClick ? 1 : catalogItem.getAmount(), stackLimit(catalogItem, slot) - before);
        if (added <= 0) {
            viewer.sendMessage("That stack is full.");
            return;
        }
        draft[slot] = catalogItem.asQuantity(before + added);
        int remaining = catalogItem.getAmount() - added;
        catalogItem = remaining == 0 ? null : catalogItem.asQuantity(remaining);
        display(top, slot, gui);
        showControls(top, gui);
    }

    private void changeQuantity(Inventory top, int control, boolean rightClick, InventoryGUIHelper gui) {
        var item = draft[quantitySlot];
        int amount = item.getAmount();
        int limit = stackLimit(item, quantitySlot);
        int step = rightClick ? 16 : 1;
        int revised = switch (control) {
            case LESS_ONE -> Math.max(1, amount - step);
            case MORE_ONE -> amount < limit ? Math.min(limit, amount + step) : amount;
            case REMOVE -> 0;
            default -> amount;
        };
        draft[quantitySlot] = revised == 0 ? null : item.asQuantity(revised);
        display(top, quantitySlot, gui);
        if (revised == 0) {
            quantitySlot = -1;
        }
    }

    private int stackLimit(ItemStack item, int slot) {
        if (isArmorSlot(slot)) {
            return 1;
        }
        var online = snapshot.session();
        int inventoryLimit = online == null ? 64 : (slot >= ENDER_CHEST_START
                ? online.getEnderChest().getMaxStackSize() : online.getInventory().getMaxStackSize());
        return Math.min(item.getMaxStackSize(), inventoryLimit);
    }

    private boolean canEditSlot(int slot) {
        return InventoryCommands.canEditShare(editor, snapshot, InventorySlots.shareForSlot(slot));
    }

    private static boolean isValidItemForSlot(InventoryGUIHelper gui, ItemStack item, int slot) {
        return slot >= ENDER_CHEST_START || gui.isValidItemForSlot(item, slot);
    }

    private static boolean canMoveToSlot(InventoryGUIHelper gui, ItemStack item, int slot) {
        return (!isArmorSlot(slot) || item.getAmount() == 1) && isValidItemForSlot(gui, item, slot);
    }

    private static boolean isArmorSlot(int slot) {
        return slot >= 36 && slot < 40;
    }

    private void toggleEnderChest(Inventory top, InventoryGUIHelper gui) {
        clearSelection();
        if (mainContents == null) {
            mainContents = top.getContents();
            gui.populateEnderChest(top, Arrays.copyOfRange(draft, ENDER_CHEST_START, draft.length),
                    canEditSlot(ENDER_CHEST_START));
        } else {
            top.setContents(mainContents);
            mainContents = null;
        }
        showControls(top, gui);
    }

    void showControls(Inventory top, InventoryGUIHelper gui) {
        if (top.getSize() <= InventoryCommands.INVENTORY_TAB) {
            return;
        }
        top.setItem(InventoryCommands.EXIT_SLOT, gui.exitItem(true));
        for (int slot = LESS_ONE; slot <= REMOVE; slot++) {
            top.clear(slot);
        }
        if (quantitySlot >= 0) {
            var item = draft[quantitySlot];
            top.setItem(LESS_ONE, gui.createFillerItem(Material.RED_DYE, "Decrease Quantity",
                    List.of("Left-click for −1", "Right-click for −16")));
            top.setItem(SELECTION, gui.createFillerItem(Material.PAPER, "Quantity " + item.getAmount(),
                    List.of("Maximum " + stackLimit(item, quantitySlot), "Click to finish")));
            top.setItem(MORE_ONE, gui.createFillerItem(Material.LIME_DYE, "Increase Quantity",
                    List.of("Left-click for +1", "Right-click for +16")));
            top.setItem(REMOVE, gui.createFillerItem(Material.BARRIER, "Remove Stack", "Clear the selected slot"));
        } else if (catalogItem != null) {
            top.setItem(SELECTION, gui.createFillerItem(catalogItem.getType(), "Place " + catalogItem.getAmount(),
                    List.of("Left-click to place the stack", "Right-click to place one", "Click here to cancel")));
        }
        top.setItem(CATALOG, gui.createFillerItem(Material.GRASS_BLOCK, "Creative Catalog", "Browse vanilla items to add"));
        var instructions = List.of("Left-click two slots to move or swap items",
                "Right-click a stack to edit its quantity", "Back or close to save");
        top.setItem(InventoryCommands.INVENTORY_TAB, snapshot.owners().containsKey(Sharables.ENDER_CHEST)
                ? gui.inventoryTab(mainContents != null, instructions)
                : gui.createFillerItem(Material.BOOK, "Editor Controls", instructions));
    }

    private boolean canMoveWithinProfile(int from, int to) {
        var source = InventorySlots.shareForSlot(from);
        var destination = InventorySlots.shareForSlot(to);
        var sourceOwner = snapshot.owners().get(source);
        var destinationOwner = snapshot.owners().get(destination);
        return sourceOwner != null && destinationOwner != null
                && sourceOwner.equals(snapshot.liveOwners().get(source))
                == destinationOwner.equals(snapshot.liveOwners().get(destination));
    }

    public boolean isBackSlot(int slot) {
        return editorContents == null && back != null && slot == InventoryCommands.BACK_SLOT;
    }

    public boolean isExitSlot(int slot) {
        return slot == InventoryCommands.EXIT_SLOT;
    }

    public void navigateBack(Player viewer) {
        if (back != null && viewer == editor && (InventoryCommands.canUse(viewer, InventoryCommands.MODIFY_PERMISSION)
                || InventoryCommands.canUse(viewer, InventoryCommands.VIEW_PERMISSION))) {
            back.run();
        }
    }

    private void display(Inventory top, int slot, InventoryGUIHelper gui) {
        var item = InventorySlots.copy(draft[slot]);
        if (slot >= ENDER_CHEST_START) {
            int chestSlot = slot - ENDER_CHEST_START;
            top.setItem(chestSlot, gui.enderChestSlot(item, chestSlot, true));
        } else {
            top.setItem(slot, item == null ? gui.createFillerItemForSlot(slot, true) : item);
        }
    }

    CompletableFuture<InventoryDataProvider.EditResult> close(Player viewer, InventoryDataProvider provider) {
        if (closed || viewer != editor || snapshot == null) {
            return CompletableFuture.completedFuture(InventoryDataProvider.EditResult.UNCHANGED);
        }
        closed = true;
        var revised = new InventorySlots(Arrays.copyOf(draft, 36),
                new ItemStack[]{draft[39], draft[38], draft[37], draft[36]}, draft[40],
                original.enderChest() == null ? null : Arrays.copyOfRange(draft, ENDER_CHEST_START, draft.length));
        return provider.commit(viewer, snapshot, original, revised);
    }

    @ApiStatus.AvailableSince("5.2")
    public @NotNull OfflinePlayer getTargetPlayer() {
        return targetPlayer;
    }

    @ApiStatus.AvailableSince("5.2")
    public @NotNull String getWorldName() {
        return worldName;
    }

    @ApiStatus.AvailableSince("5.2")
    public @NotNull ProfileType getProfileType() {
        return profileType;
    }

    @Override
    public @NotNull Inventory getInventory() {
        throw new UnsupportedOperationException("ModifiableInventoryHolder does not provide an Inventory directly.");
    }
}
