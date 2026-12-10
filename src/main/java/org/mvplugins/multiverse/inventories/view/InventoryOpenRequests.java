package org.mvplugins.multiverse.inventories.view;

import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.jvnet.hk2.annotations.Service;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Tracks pending menu opens on the server thread. */
@Service
public final class InventoryOpenRequests {
    private final Map<UUID, Request> pending = new HashMap<>();

    public Request begin(Player viewer) {
        var request = new Request(viewer);
        pending.put(viewer.getUniqueId(), request);
        return request;
    }

    public boolean finish(Request request) {
        var viewer = request.viewer;
        return pending.remove(viewer.getUniqueId(), request)
                && InventoryCommands.sameSession(viewer) && viewer.getOpenInventory() == request.origin;
    }

    public void clear(Player viewer) {
        var request = pending.get(viewer.getUniqueId());
        if (request != null && request.viewer == viewer) {
            pending.remove(viewer.getUniqueId());
        }
    }

    public void clear() {
        pending.clear();
    }

    public static final class Request {
        private final Player viewer;
        private final InventoryView origin;

        private Request(Player viewer) {
            this.viewer = viewer;
            this.origin = viewer.getOpenInventory();
        }
    }
}
