package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Flags;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.view.InventoryCommands;

@Service
final class InventoryViewCommand extends InventoriesCommand {
    private final InventoryCommands inventories;

    @Inject
    InventoryViewCommand(InventoryCommands inventories) {
        this.inventories = inventories;
    }

    @Subcommand("view")
    @CommandPermission(InventoryCommands.VIEW_PERMISSION)
    @CommandCompletion("@mvinvplayernames @mvworlds")
    @Syntax("<player> <world>")
    @Description("View a player's inventory in a specific world.")
    void onInventoryViewCommand(@NotNull MVCommandIssuer issuer, @Flags("resolve=issuerOnly") @NotNull Player player,
            @Syntax("<player>") @Description("Online or offline player") OfflinePlayer targetPlayer,
            @Syntax("<world>") @Description("The world the player's inventory is in") String world) {
        inventories.open(issuer, player, targetPlayer, world, false);
    }
}
