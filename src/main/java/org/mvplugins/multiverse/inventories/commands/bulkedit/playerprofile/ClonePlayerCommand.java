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

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
public class ClonePlayerCommand extends BulkEditCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final @NotNull CommandQueueManager commandQueueManager;
    private final @NotNull IncludeGroupsWorldsFlag flags;

    @Inject
    ClonePlayerCommand(@NotNull BulkEditCreator bulkEditCreator,
                       @NotNull CommandQueueManager commandQueueManager,
                       @NotNull IncludeGroupsWorldsFlag flags
    ) {
        super(bulkEditCreator);
        this.commandQueueManager = commandQueueManager;
        this.flags = flags;
    }

    @Subcommand("bulkedit playerprofile clone-player")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayername @mvinvplayername @mvinvcontainerkeys @mvinvprofiletypes:multiple " +
            "@flags:groupName=" + IncludeGroupsWorldsFlag.NAME)
    @Syntax("<from-player> <to-player> <groups/worlds> [profile-types] [--include-groups-worlds]")
    void onCommand(
            MVCommandIssuer issuer,

            @Syntax("<from-player>")
            GlobalProfileKey fromPlayer,

            @Syntax("<to-player>")
            GlobalProfileKey[] toPlayers,

            @Syntax("<groups/worlds>")
            ContainerKey[] containerKeys,

            @Syntax("[profile-types]")
            ProfileType[] profileTypes,

            @Syntax("[--include-groups-worlds]")
            String[] flagArray
    ) {
        ParsedCommandFlags parsedFlags = flags.parse(flagArray);

        BulkEditAction<?> bulkEditAction = bulkEditCreator.playerProfileClonePlayer(
                fromPlayer,
                new PlayerProfilesPayload(
                        toPlayers,
                        containerKeys,
                        profileTypes,
                        parsedFlags.hasFlag(flags.includeGroupsWorlds)
                )
        );

        outputActionSummary(issuer, bulkEditAction);

        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_PLAYERPROFILE_CLONEPLAYER_CONFIRMPROMPT,
                        replace("{fromplayer}").with(fromPlayer.getPlayerName()),
                        replace("{toplayers}").with(toPlayers.length == 1
                                ? toPlayers[0].getPlayerName()
                                : toPlayers.length + " players")))
                .action(() -> runBulkEditAction(issuer, bulkEditAction)));
    }
}
