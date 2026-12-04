package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;

@Service
final class IntegrationsCommand extends InventoriesCommand {

    private final MultiverseInventories plugin;

    @Inject
    IntegrationsCommand(MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    @Subcommand("integrations")
    @CommandPermission("inventorynexus.debug")
    void show(MVCommandIssuer issuer) {
        issuer.sendInfo(plugin.getIntegrationStatus());
    }
}
