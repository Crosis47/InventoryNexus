package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;

@Service
final class StorageCommand extends InventoriesCommand {

    private final MultiverseInventories plugin;

    @Inject
    StorageCommand(MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    @Subcommand("storage")
    @CommandPermission("inventorynexus.config")
    @Description("Show the active profile storage and pending writes.")
    void onStorage(MVCommandIssuer issuer) {
        issuer.getIssuer().sendMessage("InventoryNexus profile storage: " + plugin.getStorageRuntime().status());
    }
}
