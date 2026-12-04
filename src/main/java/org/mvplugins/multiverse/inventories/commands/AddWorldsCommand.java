package org.mvplugins.multiverse.inventories.commands;

import org.bukkit.Bukkit;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.flag.CommandFlag;
import org.mvplugins.multiverse.inventories.internal.command.flag.CommandFlagsManager;
import org.mvplugins.multiverse.inventories.internal.command.flag.FlagBuilder;
import org.mvplugins.multiverse.inventories.internal.command.flag.ParsedCommandFlags;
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
import org.mvplugins.multiverse.inventories.util.GroupWorldNameValidator;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.Arrays;
import java.util.List;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class AddWorldsCommand extends InventoriesCommand {

    private final WorldGroupManager worldGroupManager;
    private final GroupWorldNameValidator groupWorldNameValidator;
    private final Flags flags;

    @Inject
    AddWorldsCommand(
            @NotNull WorldGroupManager worldGroupManager,
            @NotNull GroupWorldNameValidator groupWorldNameValidator,
            @NotNull Flags flags
    ) {
        this.worldGroupManager = worldGroupManager;
        this.groupWorldNameValidator = groupWorldNameValidator;
        this.flags = flags;
    }

    @Subcommand("add-worlds")
    @CommandPermission("inventorynexus.addworlds")
    @CommandCompletion("@worldGroups @mvworlds:multiple,scope=both, @flags:groupName=" + Flags.NAME)
    @Syntax("<group> <world[,extra]> [--skip-exist-check]")
    @Description("Adds a World to a World Group.")
    void onAddWorldCommand(
            MVCommandIssuer issuer,

            @Syntax("<group>")
            @Description("Group you want to add the world to.")
            WorldGroup group,

            @Syntax("<world>")
            @Description("World name to add.")
            String worlds,

            @Syntax("[--skip-exist-check]")
            String[] flagArray
    ) {
        ParsedCommandFlags parsedFlags = flags.parse(flagArray);
        List<String> worldNames = Arrays.stream(REPatterns.COMMA.split(worlds))
                .map(String::toLowerCase)
                .toList();
        if (!parsedFlags.hasFlag(flags.skipExistCheck)) {
            for (String worldName : worldNames) {
                if (!groupWorldNameValidator.validateWorldName(worldName)) {
                    issuer.sendError(MVInvi18n.ERROR_NOWORLD, replace("{world}").with(worldName));
                    return;
                }
            }
        }
        String worldNamesString = String.join(", ", worldNames);
        if (!group.getConfigWorlds().addAll(worldNames)) {
            issuer.sendError(MVInvi18n.ADDWORLD_WORLDALREADYEXISTS,
                    replace("{group}").with(group.getName()),
                    replace("{world}").with(worldNamesString));
            return;
        }
        worldGroupManager.updateGroup(group);
        issuer.sendInfo(MVInvi18n.ADDWORLD_WORLDADDED,
                replace("{group}").with(group.getName()),
                replace("{world}").with(worldNamesString));
        worldGroupManager.checkForConflicts().sendConflictIssue(issuer);
    }

    @Service
    private static final class Flags extends FlagBuilder {
        private static final String NAME = "mvinvaddworlds";

        @Inject
        private Flags(@NotNull CommandFlagsManager flagsManager) {
            super(NAME, flagsManager);
        }

        private final CommandFlag skipExistCheck = flag(CommandFlag.builder("--skip-exist-check")
                .addAlias("-s")
                .build());
    }
}
