package org.mvplugins.multiverse.inventories.view;

import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import org.mvplugins.multiverse.inventories.profile.InventoryProfileChange;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.concurrent.CompletionException;
import java.util.logging.Level;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
public final class InventoryCommands {
    public static final String VIEW_PERMISSION = "inventorynexus.view";
    public static final String MODIFY_PERMISSION = "inventorynexus.view.modify";

    private final MultiverseInventories plugin;
    private final InventoryDataProvider data;
    private final InventoryGUIHelper gui;

    @Inject
    InventoryCommands(MultiverseInventories plugin, InventoryDataProvider data, InventoryGUIHelper gui) {
        this.plugin = plugin;
        this.data = data;
        this.gui = gui;
    }

    public void open(MVCommandIssuer issuer, Player viewer, OfflinePlayer target, String requestedWorld, boolean modify) {
        String name = target.getName() == null ? target.getUniqueId().toString() : target.getName();
        String permission = modify ? MODIFY_PERMISSION : VIEW_PERMISSION;
        issuer.sendInfo(MVInvi18n.INVENTORY_LOADING, replace("{player}").with(name));
        data.loadKnownWorld(target, requestedWorld).whenComplete((snapshot, failure) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!sameSession(viewer)) {
                return;
            }
            if (!canUse(viewer, permission)) {
                issuer.sendError("You no longer have permission to open this inventory.");
                return;
            }
            try {
                if (failure != null) {
                    throw new CompletionException(failure);
                }
                if (!data.isCurrent(snapshot, target)) {
                    throw InventoryProfileChange.conflict();
                }
                String world = snapshot.world();
                if (snapshot.data().status == InventoryStatus.NO_DATA_FOUND) {
                    issuer.sendError(snapshot.data().status.message(name, world));
                    return;
                }
                if (modify && viewer.getUniqueId().equals(snapshot.target())
                        && snapshot.liveOwners().entrySet().stream().anyMatch(entry ->
                            InventorySlots.SHARES.contains(entry.getKey())
                            && entry.getValue().equals(snapshot.owners().get(entry.getKey())))) {
                    issuer.sendError(MVInvi18n.INVENTORY_MODIFYLIVESELF);
                    return;
                }
                var holder = modify ? new ModifiableInventoryHolder(target, viewer, snapshot) : new ReadOnlyInventoryHolder();
                var inventory = Bukkit.createInventory(holder, 45, (modify ? "Modify " : "") + name + " @ " + world);
                gui.populateInventoryGUI(inventory, snapshot.data(), modify);
                viewer.openInventory(inventory);
                if (viewer.getOpenInventory().getTopInventory().getHolder() != holder) {
                    return;
                }
                issuer.sendInfo(snapshot.data().status.message(name, world));
                if (modify) {
                    issuer.sendInfo("Click two target slots to move or swap items. Closing saves completed moves.");
                }
            } catch (RuntimeException error) {
                var cause = unwrap(error);
                issuer.sendError(MVInvi18n.INVENTORY_LOADFAILED,
                        replace("{error}").with(cause.getMessage() == null
                                ? Message.of(MVInvi18n.INVENTORY_UNKNOWNLOADERROR) : cause.getMessage()));
                if (!(cause instanceof InventoryProfileChange.Refused)) {
                    plugin.getLogger().log(Level.WARNING, "Could not open inventory for " + name, cause);
                }
            }
        }));
    }

    static Throwable unwrap(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        return error;
    }

    public static boolean sameSession(Player viewer) {
        return viewer.isOnline() && Bukkit.getPlayer(viewer.getUniqueId()) == viewer;
    }

    public static boolean canUse(Player viewer, String permission) {
        return sameSession(viewer) && viewer.hasPermission(permission);
    }

    public void save(Player viewer, ModifiableInventoryHolder holder) {
        var commit = holder.close(viewer, data);
        commit.whenComplete((result, failure) -> {
            Runnable report = () -> {
                if (failure != null) {
                    var cause = unwrap(failure);
                    if (!(cause instanceof InventoryProfileChange.Refused)) {
                        plugin.getLogger().log(Level.WARNING, "Inventory edit failed for " + holder.getTargetPlayer().getUniqueId(), cause);
                    }
                    if (sameSession(viewer)) {
                        viewer.sendMessage("Inventory edit refused. " + (cause.getMessage() == null
                                ? "Inventory data is unavailable." : cause.getMessage()));
                    }
                } else if (sameSession(viewer) && result != InventoryDataProvider.EditResult.UNCHANGED) {
                    viewer.sendMessage(switch (result) {
                        case APPLIED_LIVE -> "Inventory edit applied to the live inventory.";
                        case LIVE_SAVE_DEFERRED -> "Inventory edit applied live. Saving will retry with normal player saves.";
                        case SAVED -> "Inventory edit saved to the stored inventory.";
                        case SAVED_FOR_LOGIN -> "Inventory edit saved. Affected carried slots are queued for reload at login.";
                        case UNCHANGED -> throw new IllegalStateException();
                    });
                }
            };
            if (Bukkit.isPrimaryThread()) {
                report.run();
            } else if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, report);
            }
        });
    }
}
