package org.mvplugins.multiverse.inventories.listeners;

import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.annotations.DefaultEventPriority;
import org.mvplugins.multiverse.inventories.internal.dynamiclistener.annotations.EventMethod;
import org.mvplugins.multiverse.inventories.view.InventoryCommands;
import org.mvplugins.multiverse.inventories.view.InventoryGUIHelper;
import org.mvplugins.multiverse.inventories.view.ModifiableInventoryHolder;
import org.mvplugins.multiverse.inventories.view.ReadOnlyInventoryHolder;

@Service
final class InventoryViewListener implements MVInvListener {
    private final MultiverseInventories plugin;
    private final InventoryCommands commands;
    private final InventoryGUIHelper gui;

    @Inject
    InventoryViewListener(MultiverseInventories plugin, InventoryCommands commands, InventoryGUIHelper gui) {
        this.plugin = plugin;
        this.commands = commands;
        this.gui = gui;
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.HIGHEST)
    void onInventoryClick(InventoryClickEvent event) {
        var holder = event.getInventory().getHolder();
        if (!(holder instanceof ReadOnlyInventoryHolder) && !(holder instanceof ModifiableInventoryHolder)) {
            return;
        }
        boolean allowed = !event.isCancelled();
        event.setCancelled(true);
        if (!allowed || !(event.getWhoClicked() instanceof Player viewer)) {
            return;
        }
        int slot = event.getRawSlot();
        boolean topSlot = slot >= 0 && slot < event.getView().getTopInventory().getSize();
        if (holder instanceof ReadOnlyInventoryHolder readOnly && readOnly.isInteractive()
                && topSlot
                && (event.getClick() == ClickType.LEFT || event.getClick() == ClickType.RIGHT)) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                var top = viewer.getOpenInventory().getTopInventory();
                if (viewer.isOnline() && top != null && top.getHolder() == readOnly) {
                    readOnly.navigate(viewer, slot);
                }
            });
        }
        if (holder instanceof ModifiableInventoryHolder editor && topSlot
                && (event.getClick() == ClickType.LEFT || event.getClick() == ClickType.RIGHT)) {
            if (editor.isExitSlot(slot) || editor.isBackSlot(slot)) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    var top = viewer.getOpenInventory().getTopInventory();
                    if (viewer.isOnline() && top != null && top.getHolder() == editor) {
                        if (editor.isExitSlot(slot)) {
                            viewer.closeInventory();
                        } else if (editor.isBackSlot(slot)) {
                            editor.navigateBack(viewer);
                        }
                    }
                });
                return;
            }
            if (event.getCursor().isEmpty()) {
                editor.click(viewer, event.getInventory(), slot, event.getClick() == ClickType.RIGHT, gui);
            }
        }
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.HIGHEST)
    void onInventoryDrag(InventoryDragEvent event) {
        var holder = event.getInventory().getHolder();
        if (holder instanceof ReadOnlyInventoryHolder || holder instanceof ModifiableInventoryHolder) {
            event.setCancelled(true);
        }
    }

    @EventMethod
    @DefaultEventPriority(EventPriority.NORMAL)
    void onInventoryClose(InventoryCloseEvent event) {
        switch (event.getReason()) {
            case DISCONNECT, DEATH, UNLOADED -> { return; }
            default -> { }
        }
        if (event.getInventory().getHolder() instanceof ModifiableInventoryHolder holder
                && event.getPlayer() instanceof Player editor) {
            commands.save(editor, holder);
        }
    }
}
