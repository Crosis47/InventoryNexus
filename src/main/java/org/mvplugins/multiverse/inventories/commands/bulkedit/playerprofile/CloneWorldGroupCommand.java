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
import io.vavr.collection.Array;
import org.mvplugins.multiverse.inventories.commands.bulkedit.BulkEditCommand;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditAction;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator;
import org.mvplugins.multiverse.inventories.profile.bulkedit.PlayerProfilesPayload;
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.Objects;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
public class CloneWorldGroupCommand extends BulkEditCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    private final IncludeGroupsWorldsFlag flags;

    @Inject
    CloneWorldGroupCommand(@NotNull BulkEditCreator bulkEditCreator,
                           @NotNull CommandQueueManager commandQueueManager,
                           @NotNull IncludeGroupsWorldsFlag flags
    ) {
        super(bulkEditCreator);
        this.commandQueueManager = commandQueueManager;
        this.flags = flags;
    }

    @Subcommand("bulkedit playerprofile clone-world-group")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayernames @mvinvcontainerkey @mvinvcontainerkeys @mvinvprofiletypes:multiple " +
            "@flags:groupName=" + IncludeGroupsWorldsFlag.NAME)
    @Syntax("<players> <from-group/world> <to-groups/worlds> [profile-type]")
    void onCommand(
            MVCommandIssuer issuer,

            @Syntax("<players>")
            GlobalProfileKey[] globalProfileKeys,

            @Syntax("<from-group/world>")
            ContainerKey fromContainerKey,

            @Syntax("<to-groups/worlds>")
            ContainerKey[] toContainerKeys,

            @Syntax("[profile-types]")
            ProfileType[] profileTypes,

            @Syntax("[--include-groups-worlds]")
            String[] flagArray
    ) {
        if (Array.of(toContainerKeys)
                .find(toKey -> Objects.equals(fromContainerKey, toKey))
                .peek(toKey -> issuer.sendError(MVInvi18n.BULKEDIT_PLAYERPROFILE_CLONEWORLDGROUP_SAMECONTAINER,
                        replace("{containertype}").with(toKey.getContainerType()),
                        replace("{container}").with(toKey.getDataName())))
                .isDefined()) {
            return;
        }

        ParsedCommandFlags parsedFlags = flags.parse(flagArray);

        BulkEditAction<?> bulkEditAction = bulkEditCreator.playerProfileCloneWorldGroup(
                fromContainerKey,
                new PlayerProfilesPayload(
                        globalProfileKeys,
                        toContainerKeys,
                        profileTypes,
                        parsedFlags.hasFlag(flags.includeGroupsWorlds)
                )
        );

        outputActionSummary(issuer, bulkEditAction);

        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_PLAYERPROFILE_CLONEWORLDGROUP_CONFIRMPROMPT,
                        replace("{containertype}").with(fromContainerKey.getContainerType()),
                        replace("{container}").with(fromContainerKey.getDataName())))
                .action(() -> runBulkEditAction(issuer, bulkEditAction)));
    }
}
