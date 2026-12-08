package org.mvplugins.multiverse.inventories.commands.bulkedit.playerprofile;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.flag.ParsedCommandFlags;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.inventories.commands.bulkedit.BulkEditCommand;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditAction;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator;
import org.mvplugins.multiverse.inventories.profile.bulkedit.PlayerProfilesPayload;
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

@Service
final class ClearCommand extends BulkEditCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    private final IncludeGroupsWorldsFlag flags;

    @Inject
    ClearCommand(
            @NotNull BulkEditCreator bulkEditCreator,
            @NotNull CommandQueueManager commandQueueManager,
            @NotNull IncludeGroupsWorldsFlag flags
    ) {
        super(bulkEditCreator);
        this.commandQueueManager = commandQueueManager;
        this.flags = flags;
    }

    @Subcommand("bulkedit playerprofile clear")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayernames @mvinvcontainerkeys @mvinvprofiletypes:multiple @flags:groupName=" + IncludeGroupsWorldsFlag.NAME)
    @Syntax("<players> <groups/worlds> [profile-type] [--include-groups-worlds]")
    void onCommand(
            MVCommandIssuer issuer,

            @Syntax("<players>")
            GlobalProfileKey[] globalProfileKeys,

            @Syntax("<groups/worlds>")
            ContainerKey[] containerKeys,

            @Syntax("[profile-types]")
            ProfileType[] profileTypes,

            @Syntax("[--include-groups-worlds]")
            String[] flagArray
    ) {
        ParsedCommandFlags parsedFlags = flags.parse(flagArray);

        BulkEditAction<?> bulkEditAction = bulkEditCreator.playerProfileClear(
                new PlayerProfilesPayload(
                        globalProfileKeys,
                        containerKeys,
                        profileTypes,
                        parsedFlags.hasFlag(flags.includeGroupsWorlds)
                )
        );

        outputActionSummary(issuer, bulkEditAction);

        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_PLAYERPROFILE_CLEAR_CONFIRMPROMPT))
                .action(() -> runBulkEditAction(issuer, bulkEditAction)));
    }
}
