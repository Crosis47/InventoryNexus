package org.mvplugins.multiverse.inventories.commands.bulkedit.globalprofile;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.mvplugins.multiverse.inventories.commands.bulkedit.BulkEditCommand;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class ModifyCommand extends BulkEditCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    @Inject
    ModifyCommand(CommandQueueManager commandQueueManager, BulkEditCreator bulkEditCreator) {
        super(bulkEditCreator);
        this.commandQueueManager = commandQueueManager;
    }

    @Subcommand("bulkedit globalprofile modify")
    @CommandPermission(PERMISSION)
    @CommandCompletion("load-on-login|last-world @empty @mvinvplayernames")
    @Syntax("<property> <value> <players>")
    void onCommand(
            MVCommandIssuer issuer,

            @Syntax("<property>")
            String property,

            @Syntax("<value>")
            String value,

            @Syntax("<players>")
            GlobalProfileKey[] profileKeys
    ) {
        commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                .prompt(Message.of(MVInvi18n.BULKEDIT_GLOBALPROFILE_MODIFY_CONFIRMPROMPT,
                        replace("{property}").with(property),
                        replace("{value}").with(value),
                        replace("{count}").with(profileKeys.length)))
                .action(() -> doModify(issuer, property, value, profileKeys)));
    }

    private void doModify(MVCommandIssuer issuer, String property, String value, GlobalProfileKey[] profileKeys) {
        runBulkEditAction(issuer, bulkEditCreator.globalProfileModify(profileKeys, property, value), result -> {
            for (var outcome : result.getOutcomes()) {
                if (outcome.status() == BulkEditResult.Status.INVALID_PROPERTY
                        || outcome.status() == BulkEditResult.Status.STORAGE_FAILED) {
                    var profile = (GlobalProfileKey) outcome.target();
                    issuer.sendError(MVInvi18n.BULKEDIT_GLOBALPROFILE_MODIFY_FAILED,
                            replace("{property}").with(property),
                            replace("{profile}").with(profile.getPlayerName()),
                            replace("{error}").with(outcome.detail()));
                }
            }
            outputResult(issuer, result);
        });
    }
}
