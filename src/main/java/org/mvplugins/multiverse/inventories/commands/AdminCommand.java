package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Flags;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.history.InventoryAdminMenu;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;

@Service
final class AdminCommand extends InventoriesCommand {
    private final InventoryAdminMenu menu;

    @Inject
    AdminCommand(InventoryAdminMenu menu) {
        this.menu = menu;
    }

    @Subcommand("admin")
    @Description("Open the inventory administration menu.")
    void admin(MVCommandIssuer issuer, @Flags("resolve=issuerOnly") Player viewer) {
        menu.open(viewer, issuer);
    }
}
