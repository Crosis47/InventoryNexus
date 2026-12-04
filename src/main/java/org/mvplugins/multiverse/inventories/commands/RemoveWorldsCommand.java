package org.mvplugins.multiverse.inventories.commands;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.utils.REPatterns;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Single;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.Arrays;
import java.util.List;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;


@Service
final class RemoveWorldsCommand extends InventoriesCommand {

    private final WorldGroupManager worldGroupManager;

    @Inject
    RemoveWorldsCommand(@NotNull WorldGroupManager worldGroupManager) {
        this.worldGroupManager = worldGroupManager;
    }

    @Subcommand("remove-worlds")
    @CommandPermission("inventorynexus.removeworlds")
    @CommandCompletion("@worldGroups @worldGroupWorlds")
    @Syntax("<group>, <world[,extra]>")
    @Description("Adds a World to a World Group.")
    void onRemoveWorldCommand(
            MVCommandIssuer issuer,

            @Syntax("<group>")
            @Description("Group you want to remove the world from.")
            @NotNull WorldGroup group,

            @Single
            @Syntax("<world[,extra]>")
            @Description("World name to remove.")
            String worldNames
    ) {
        List<String> worldNamesArr = Arrays.stream(REPatterns.COMMA.split(worldNames)).toList();
        if (!group.removeWorlds(worldNamesArr)) {
            issuer.sendError(MVInvi18n.REMOVEWORLD_WORLDNOTINGROUP,
                    replace("{group}").with(group.getName()),
                    replace("{world}").with(worldNames));
            return;
        }
        issuer.sendInfo(MVInvi18n.REMOVEWORLD_WORLDREMOVED,
                replace("{group}").with(group.getName()),
                replace("{world}").with(worldNames));
        worldGroupManager.checkForConflicts().sendConflictIssue(issuer);
    }
}
