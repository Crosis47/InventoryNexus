package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;

import java.io.IOException;
import java.util.logging.Level;

@Service
final class StorageCommand extends InventoriesCommand {

    private static final String RESET_PERMISSION = "inventorynexus.storage.reset";
    private final MultiverseInventories plugin;
    private final CommandQueueManager confirmations;

    @Inject
    StorageCommand(MultiverseInventories plugin, CommandQueueManager confirmations) {
        this.plugin = plugin;
        this.confirmations = confirmations;
    }

    @Subcommand("storage")
    @CommandPermission("inventorynexus.config")
    @Description("Show the active profile storage and pending writes.")
    void onStorage(MVCommandIssuer issuer) {
        issuer.getIssuer().sendMessage("InventoryNexus profile storage: " + plugin.getStorageRuntime().status());
    }

    @Subcommand("storage reset")
    @CommandPermission(RESET_PERMISSION)
    @Description("Schedule a backed-up reset of InventoryNexus MariaDB data for the next restart.")
    void onReset(MVCommandIssuer issuer) {
        var storage = plugin.getStorageRuntime();
        if (!storage.usesMariaDb()) {
            issuer.sendError("Seasonal database reset requires active MariaDB storage.");
            return;
        }
        confirmations.addToQueue(CommandQueuePayload.issuer(issuer, RESET_PERMISSION)
                .prompt(Message.of("Reset all InventoryNexus MariaDB profiles, name records, and history at the next restart? "
                        + "InventoryNexus backs up these tables before clearing them."))
                .action(() -> {
                    try {
                        storage.scheduleSeasonalReset();
                        issuer.sendInfo("Seasonal database reset scheduled. Restart the server to apply it.");
                    } catch (IOException failure) {
                        plugin.getLogger().log(Level.WARNING, "Could not schedule an InventoryNexus seasonal reset", failure);
                        issuer.sendError("Could not save the seasonal reset request. See the server log.");
                    } catch (IllegalStateException failure) {
                        issuer.sendError(failure.getMessage());
                    }
                }));
    }
}
