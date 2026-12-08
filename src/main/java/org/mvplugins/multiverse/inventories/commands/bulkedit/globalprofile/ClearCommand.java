package org.mvplugins.multiverse.inventories.commands.bulkedit.globalprofile;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.flag.CommandFlag;
import org.mvplugins.multiverse.inventories.internal.command.flag.CommandFlagsManager;
import org.mvplugins.multiverse.inventories.internal.command.flag.FlagBuilder;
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
import org.mvplugins.multiverse.inventories.commands.InventoriesCommand;
import org.mvplugins.multiverse.inventories.commands.bulkedit.BulkEditCommand;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditAction;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

@Service
final class ClearCommand extends BulkEditCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    private final Flags flags;

    @Inject
    ClearCommand(
            @NotNull BulkEditCreator bulkEditCreator,
            @NotNull CommandQueueManager commandQueueManager,
            @NotNull Flags flags
    ) {
        super(bulkEditCreator);
        this.commandQueueManager = commandQueueManager;
        this.flags = flags;
    }

    @Subcommand("bulkedit globalprofile clear")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayernames @flags:groupName=" + Flags.NAME)
    @Syntax("<players> [--clear-all-player-profiles]")
    void onCommand(
            MVCommandIssuer issuer,

            @Syntax("<players>")
            GlobalProfileKey[] globalProfileKeys,

            @Syntax("[--clear-all-playerprofiles]")
            String[] flagArray
    ) {
        ParsedCommandFlags parsedFlags = flags.parse(flagArray);

        BulkEditAction<?> bulkEditAction = bulkEditCreator.globalProfileClear(
                globalProfileKeys,
                parsedFlags.hasFlag(flags.clearAllPlayerProfiles)
        );

        outputActionSummary(issuer, bulkEditAction);

        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_GLOBALPROFILE_CLEAR_CONFIRMPROMPT))
                .action(() -> runBulkEditAction(issuer, bulkEditAction)));
    }

    @Service
    private static final class Flags extends FlagBuilder {
    private static final String PERMISSION = "inventorynexus.bulkedit";
        private static final String NAME = "mvinvbulkeditglobalprofileclear";

        @Inject
        private Flags(@NotNull CommandFlagsManager flagsManager) {
            super(NAME, flagsManager);
        }

        private final CommandFlag clearAllPlayerProfiles = flag(CommandFlag.builder("--clear-all-player-profiles")
                .addAlias("-a")
                .build());
    }
}
