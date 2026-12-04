package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;

@Service
final class ConfirmCommand extends InventoriesCommand {

    private final CommandQueueManager queue;

    @Inject
    ConfirmCommand(CommandQueueManager queue) {
        this.queue = queue;
    }

    @Subcommand("confirm")
    void confirm(MVCommandIssuer issuer, String code) {
        queue.confirm(issuer, code);
    }
}
