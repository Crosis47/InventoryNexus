package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Optional;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;

@Service
final class StorageCommand extends InventoriesCommand {

    private final MultiverseInventories plugin;
    private final CommandQueueManager confirmations;
    private final SeasonalReset reset;

    @Inject
    StorageCommand(MultiverseInventories plugin, CommandQueueManager confirmations, SeasonalReset reset) {
        this.plugin = plugin;
        this.confirmations = confirmations;
        this.reset = reset;
    }

    @Subcommand("storage")
    @CommandPermission("inventorynexus.config")
    @Description("Show the active profile storage and pending writes.")
    void onStorage(MVCommandIssuer issuer) {
        issuer.getIssuer().sendMessage("InventoryNexus profile storage: " + plugin.getStorageRuntime().status());
    }

    @Subcommand("storage reset")
    @CommandPermission(SeasonalReset.PERMISSION)
    @Description("Schedule a seasonal reset of InventoryNexus MariaDB data for the next full restart.")
    @Syntax("[--clear-advancements]")
    void onReset(MVCommandIssuer issuer, @Optional String option) {
        if (!reset.available()) {
            issuer.sendError(SeasonalReset.REQUIRES_MARIADB);
            return;
        }
        boolean clearAdvancements = "--clear-advancements".equals(option);
        if (option != null && !clearAdvancements) {
            issuer.sendError("Usage: /inventorynexus storage reset [--clear-advancements]");
            return;
        }
        String advancements = clearAdvancements
                ? "Server-wide advancement progress will be archived and cleared. "
                : "Server-wide advancement progress will be kept. ";
        confirmations.addToQueue(CommandQueuePayload.issuer(issuer, SeasonalReset.PERMISSION)
                .prompt(Message.of("Reset all InventoryNexus MariaDB profiles, name records, and history at the next restart? "
                        + "The automatic ZIP covers InventoryNexus tables, markers and pending writes only. " + advancements
                        + "First login overwrites native items, position and player stats. " + SeasonalReset.BACKUP_REMINDER))
                .action(() -> reset.schedule(issuer, clearAdvancements)));
    }
}
