package org.mvplugins.multiverse.inventories.commands;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import co.aikar.commands.BukkitCommandIssuer;
import co.aikar.commands.annotation.CommandAlias;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class AddSharesCommand extends InventoriesCommand {

    private final WorldGroupManager worldGroupManager;

    @Inject
    AddSharesCommand(@NotNull WorldGroupManager worldGroupManager) {
        this.worldGroupManager = worldGroupManager;
    }

    @Subcommand("add-shares")
    @CommandPermission("inventorynexus.addshares")
    @CommandCompletion("@worldGroups @shares")
    @Syntax("<group> <share[,extra]>")
    @Description("Add one or more shares to a group.")
    void onAddSharesCommand(
            MVCommandIssuer issuer,

            @Syntax("<group>")
            @Description("Group you want to add the shares to.")
            WorldGroup group,

            @Syntax("<share[,extra]>")
            @Description("One or more sharables to add.")
            Shares shares
    ) {
        group.getShares().mergeShares(shares);
        worldGroupManager.updateGroup(group);
        var negativeshares = Sharables.allOf();
        negativeshares.setSharing(group.getShares(), false);
        issuer.sendInfo(MVInvi18n.SHARES_NOWSHARING,
                replace("{group}").with(group.getName()),
                replace("{shares}").with(group.getShares().toStringList()),
                replace("{negativeshares}").with(negativeshares.toStringList()));
        worldGroupManager.checkForConflicts().sendConflictIssue(issuer);
    }
}
