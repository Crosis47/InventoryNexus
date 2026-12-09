package org.mvplugins.multiverse.inventories.view;

import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

/** Holds a detached editor draft. Only a committed move changes the target's custody. */
@ApiStatus.Experimental
@ApiStatus.AvailableSince("5.2")
public final class ModifiableInventoryHolder implements InventoryHolder {
    private final OfflinePlayer targetPlayer;
    private final String worldName;
    private final ProfileType profileType;
    private final Player editor;
    private final InventorySnapshot snapshot;
    private final Runnable back;
    private final InventorySlots original;
    private final ItemStack[] draft;
    private int selected = -1;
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
        draft = original == null ? null : new ItemStack[41];
        if (draft != null) {
            System.arraycopy(original.contents(), 0, draft, 0, 36);
            for (int slot = 36; slot < 40; slot++) {
                draft[slot] = original.armor()[39 - slot];
            }
            draft[40] = original.offHand();
        }
    }

    /**
     * Only the draft changes. No item ever enters a Bukkit cursor, the viewer inventory or a dropped entity.
     * A refused or abandoned draft has no outstanding transfer to reverse.
     */
    public void click(Player viewer, Inventory top, int slot, InventoryGUIHelper gui) {
        if (viewer != editor || closed || slot < 0 || slot >= 41
                || !InventoryCommands.canUse(viewer, InventoryCommands.MODIFY_PERMISSION)) {
            return;
        }
        if (selected < 0) {
            if (draft[slot] != null) {
                selected = slot;
                viewer.sendActionBar(net.kyori.adventure.text.Component.text("Choose a target slot."));
            }
            return;
        }
        int from = selected;
        selected = -1;
        if (from == slot) {
            return;
        }
        if (snapshot.selectedProfile() != null && !canMoveWithinProfile(from, slot)) {
            viewer.sendMessage("Choose two slots owned by the same live or stored inventory.");
            return;
        }
        var moving = draft[from];
        var displaced = draft[slot];
        if (!gui.isValidItemForSlot(moving, slot) || (displaced != null && !gui.isValidItemForSlot(displaced, from))) {
            viewer.sendMessage("That item cannot be moved into the selected equipment slot.");
            return;
        }
        draft[slot] = moving;
        draft[from] = displaced;
        display(top, slot, gui);
        display(top, from, gui);
    }

    private boolean canMoveWithinProfile(int from, int to) {
        var source = InventorySlots.shareForSlot(from);
        var destination = InventorySlots.shareForSlot(to);
        return snapshot.owners().containsKey(destination)
                && snapshot.selectedProfile().equals(snapshot.liveOwners().get(source))
                == snapshot.selectedProfile().equals(snapshot.liveOwners().get(destination));
    }

    public boolean isBackSlot(int slot) {
        return back != null && slot == InventoryCommands.BACK_SLOT;
    }

    public void navigateBack(Player viewer) {
        if (back != null && viewer == editor && (InventoryCommands.canUse(viewer, InventoryCommands.MODIFY_PERMISSION)
                || InventoryCommands.canUse(viewer, InventoryCommands.VIEW_PERMISSION))) {
            back.run();
        }
    }

    private void display(Inventory top, int slot, InventoryGUIHelper gui) {
        var item = InventorySlots.copy(draft[slot]);
        top.setItem(slot, item == null && slot >= 36 ? gui.createFillerItemForSlot(slot, true) : item);
    }

    CompletableFuture<InventoryDataProvider.EditResult> close(Player viewer, InventoryDataProvider provider) {
        if (closed || viewer != editor || snapshot == null) {
            return CompletableFuture.completedFuture(InventoryDataProvider.EditResult.UNCHANGED);
        }
        closed = true;
        var revised = new InventorySlots(Arrays.copyOf(draft, 36),
                new ItemStack[]{draft[39], draft[38], draft[37], draft[36]}, draft[40]);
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
