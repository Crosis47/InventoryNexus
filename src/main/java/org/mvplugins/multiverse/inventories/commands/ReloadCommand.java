package org.mvplugins.multiverse.inventories.commands;

import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

@Service
class ReloadCommand extends InventoriesCommand {

    private final MultiverseInventories plugin;

    @Inject
    ReloadCommand(@NotNull MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    @Subcommand("reload")
    @CommandPermission("inventorynexus.reload")
    @Description("Reloads config file")
    void onReloadCommand(@NotNull MVCommandIssuer issuer) {
        this.plugin.reloadConfig();
        issuer.sendInfo(MVInvi18n.RELOAD_COMPLETE);
    }

}
