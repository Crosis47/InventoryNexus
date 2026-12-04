package org.mvplugins.multiverse.inventories.commands;

import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import co.aikar.commands.CommandHelp;
import co.aikar.commands.annotation.CommandAlias;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;

@Service
final class HelpCommand extends InventoriesCommand {

    private final MVCommandManager commandManager;

    @Inject
    HelpCommand(@NotNull MVCommandManager commandManager) {
        this.commandManager = commandManager;
    }

    @co.aikar.commands.annotation.HelpCommand
    @Subcommand("help")
    @CommandPermission("inventorynexus.help")
    @CommandCompletion("@commands:inventorynexus")
    @Syntax("[filter] [page]")
    @Description("Displays a list of available commands.")
    void onUsageCommand(CommandHelp help) {
        if (help.getIssuer().isPlayer()) {
            // Prevent flooding the chat
            help.setPerPage(4);
        }
        this.commandManager.showUsage(help);
    }
}
