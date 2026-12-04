package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Flags;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.command.ProfileWorld;
import org.mvplugins.multiverse.inventories.destination.LastLocationService;

@Service
final class LastLocationCommand extends InventoriesCommand {

    private final LastLocationService locations;

    @Inject
    LastLocationCommand(LastLocationService locations) {
        this.locations = locations;
    }

    @Subcommand("lastlocation|ll")
    @CommandPermission("inventorynexus.lastlocation")
    @CommandCompletion("@mvworlds")
    void teleport(@Flags("resolve=issuerOnly") Player player, ProfileWorld target) {
        var world = Bukkit.getWorld(target.name());
        if (world == null) {
            player.sendMessage("That world is unloaded.");
            return;
        }
        if (player.getWorld().equals(world)) {
            player.sendMessage("You are already in " + world.getName() + ".");
            return;
        }
        var location = locations.resolve(player, world, world.getSpawnLocation());
        locations.teleport(player, location, true).whenComplete((success, error) -> {
            if (!Boolean.TRUE.equals(success)) {
                player.sendMessage("Could not teleport to a safe last location in " + world.getName() + ".");
            }
        });
    }
}
