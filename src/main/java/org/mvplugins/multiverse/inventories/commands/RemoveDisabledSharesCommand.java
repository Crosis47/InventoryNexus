package org.mvplugins.multiverse.inventories.commands;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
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
import org.mvplugins.multiverse.inventories.share.Shares;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class RemoveDisabledSharesCommand extends InventoriesCommand {

    private final WorldGroupManager worldGroupManager;

    @Inject
    RemoveDisabledSharesCommand(@NotNull WorldGroupManager worldGroupManager) {
        this.worldGroupManager = worldGroupManager;
    }

    @Subcommand("remove-disabled-shares")
    @CommandPermission("inventorynexus.removedisabledshares")
    @CommandCompletion("@worldGroups @shares")
    @Syntax("<group> <share[,extra]>")
    @Description("Remove one or more disabled shares from a group.")
    void onRemoveSharesCommand(
            MVCommandIssuer issuer,

            @Syntax("<group>")
            @Description("Group you want to remove the shares from.")
            WorldGroup group,

            @Syntax("<share[,extra]>")
            @Description("One or more sharables to remove.")
            Shares shares
    ) {
        group.getDisabledShares().setSharing(shares, false);
        worldGroupManager.updateGroup(group);
        issuer.sendInfo(MVInvi18n.DISABLEDSHARES_NOWSHARING,
                replace("{group}").with(group.getName()),
                replace("{shares}").with(group.getDisabledShares().toStringList()));
        worldGroupManager.checkForConflicts().sendConflictIssue(issuer);
    }
}
