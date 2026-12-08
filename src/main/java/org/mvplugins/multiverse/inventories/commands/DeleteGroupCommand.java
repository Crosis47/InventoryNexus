package org.mvplugins.multiverse.inventories.commands;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandAlias;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.group.GroupPolicyException;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class DeleteGroupCommand extends InventoriesCommand {
    private static final String PERMISSION = "inventorynexus.deletegroup";
    private final CommandQueueManager commandQueueManager;
    private final WorldGroupManager worldGroupManager;

    @Inject
    DeleteGroupCommand(
            @NotNull CommandQueueManager commandQueueManager,
            @NotNull WorldGroupManager worldGroupManager
    ) {
        this.commandQueueManager = commandQueueManager;
        this.worldGroupManager = worldGroupManager;
    }

    @Subcommand("delete-group")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@worldGroups")
    @Syntax("<group>")
    @Description("Deletes a World Group.")
    void onDeleteGroupCommand(
            MVCommandIssuer issuer,

            @Syntax("<group>")
            @Description("Inventories group to delete.")
            WorldGroup group
    ) {
        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.DELETEGROUP_CONFIRMPROMPT, replace("{group}").with(group.getName())))
                .action(() -> doDeleteGroup(issuer, group)));
        worldGroupManager.checkForConflicts().sendConflictIssue(issuer);
    }

    private void doDeleteGroup(MVCommandIssuer issuer, WorldGroup group) {
        try {
            if (worldGroupManager.removeGroup(group)) {
                issuer.sendInfo(MVInvi18n.DELETEGROUP_SUCCESS, replace("{group}").with(group.getName()));
            }
        } catch (GroupPolicyException rejected) {
            issuer.sendError(rejected.getMessage());
        }
    }
}
