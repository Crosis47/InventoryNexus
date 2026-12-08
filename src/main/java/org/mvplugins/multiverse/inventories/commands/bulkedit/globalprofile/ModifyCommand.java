package org.mvplugins.multiverse.inventories.commands.bulkedit.globalprofile;

import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.config.handle.PropertyModifyAction;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.mvplugins.multiverse.inventories.commands.InventoriesCommand;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class ModifyCommand extends InventoriesCommand {
    private static final String PERMISSION = "inventorynexus.bulkedit";

    private final CommandQueueManager commandQueueManager;
    private final ProfileDataSource profileDataSource;

    @Inject
    ModifyCommand(CommandQueueManager commandQueueManager, ProfileDataSource profileDataSource) {
        this.commandQueueManager = commandQueueManager;
        this.profileDataSource = profileDataSource;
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
        AtomicInteger counter = new AtomicInteger(0);
        CompletableFuture[] futures = Arrays.stream(profileKeys)
                .map(profileKey ->
                        profileDataSource.modifyGlobalProfile(profileKey, globalProfile ->
                                globalProfile.getStringPropertyHandle()
                                        .modifyPropertyString(property, value, PropertyModifyAction.SET)
                                        .onSuccess(ignore -> counter.incrementAndGet())
                                        .onFailure(throwable -> issuer.sendError(
                                                MVInvi18n.BULKEDIT_GLOBALPROFILE_MODIFY_FAILED,
                                                replace("{property}").with(property),
                                                replace("{profile}").with(profileKey),
                                                replace("{error}").with(throwable)))))
                .toArray(CompletableFuture[]::new);

        CompletableFuture.allOf(futures)
                .thenRun(() -> issuer.sendMessage(MVInvi18n.BULKEDIT_GLOBALPROFILE_MODIFY_SUCCESS,
                        replace("{property}").with(property),
                        replace("{value}").with(value),
                        replace("{count}").with(counter.get())));
    }
}
