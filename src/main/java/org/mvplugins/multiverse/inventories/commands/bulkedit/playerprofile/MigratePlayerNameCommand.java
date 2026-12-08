package org.mvplugins.multiverse.inventories.commands.bulkedit.playerprofile;

import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import org.jetbrains.annotations.NotNull;
import io.vavr.control.Try;
import org.mvplugins.multiverse.inventories.commands.InventoriesCommand;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

final class MigratePlayerNameCommand extends InventoriesCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    private final ProfileDataSource profileDataSource;

    MigratePlayerNameCommand(
            @NotNull CommandQueueManager commandQueueManager,
            @NotNull ProfileDataSource profileDataSource) {
        this.commandQueueManager = commandQueueManager;
        this.profileDataSource = profileDataSource;
    }

    @Subcommand("bulkedit migrate player-name")
    @CommandPermission(PERMISSION)
    @Syntax("<current-name> <new-name>")
    @Description("Only use this if automatic migration failed for some reason.")
    void onCommand(
            MVCommandIssuer issuer,
            String oldName,
            String newName
    ) {
        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEPLAYERNAME_CONFIRMPROMPT,
                        replace("{oldname}").with(oldName),
                        replace("{newname}").with(newName)))
                .action(() -> doMigration(issuer, oldName, newName)));
    }

    private void doMigration(MVCommandIssuer issuer, String oldName, String newName) {
        Try.run(() -> profileDataSource.migratePlayerProfileName(oldName, newName))
                .onFailure(e -> issuer.sendMessage(MVInvi18n.BULKEDIT_PLAYERPROFILE_MIGRATEPLAYERNAME_FAILED,
                        replace("{player}").with(oldName),
                        replace("{error}").with(e)));
    }
}
