package org.mvplugins.multiverse.inventories.commands;

import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;

import java.io.IOException;
import java.util.logging.Level;

@Service
public final class SeasonalReset {
    public static final String PERMISSION = "inventorynexus.storage.reset";
    public static final String REQUIRES_MARIADB = "Seasonal database reset requires active MariaDB storage.";
    public static final String BACKUP_REMINDER = "Before restarting, stop the server and keep matching copies of "
            + "Minecraft player data, InventoryNexus plugin data, and its MariaDB tables. "
            + "A coordinated external backup is fine.";

    private final MultiverseInventories plugin;

    @Inject
    SeasonalReset(MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    public boolean available() {
        return plugin.getStorageRuntime().usesMariaDb();
    }

    public boolean scheduled() {
        return plugin.getStorageRuntime().isSeasonalResetScheduled();
    }

    public boolean schedule(MVCommandIssuer issuer, boolean clearAdvancements) {
        if (!issuer.getIssuer().hasPermission(PERMISSION)) {
            issuer.sendError("You do not have permission to schedule a seasonal reset.");
            return false;
        }
        try {
            plugin.getStorageRuntime().scheduleSeasonalReset(clearAdvancements);
            issuer.sendInfo("Seasonal database reset scheduled for the next full restart. " + BACKUP_REMINDER);
            return true;
        } catch (IOException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not schedule an InventoryNexus seasonal reset", failure);
            issuer.sendError("Could not save the seasonal reset request. See the server log.");
        } catch (IllegalStateException failure) {
            issuer.sendError(failure.getMessage());
        }
        return false;
    }
}
