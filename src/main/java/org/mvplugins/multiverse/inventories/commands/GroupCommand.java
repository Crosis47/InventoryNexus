package org.mvplugins.multiverse.inventories.commands;

import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.commands.prompts.GroupControlPrompt;
import org.bukkit.command.CommandSender;
import org.bukkit.conversations.Conversable;
import org.bukkit.conversations.Conversation;
import org.bukkit.conversations.ConversationFactory;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

@Service
class GroupCommand extends InventoriesCommand {

    private final MultiverseInventories plugin;

    @Inject
    GroupCommand(@NotNull MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    @Subcommand("group")
    @CommandPermission("inventorynexus.group")
    @Description("Manage a world group with prompts!")
    void onGroupCommand(@NotNull MVCommandIssuer issuer) {
        if (!(issuer.getIssuer() instanceof Conversable conversable)) {
            issuer.sendError(MVInvi18n.GROUP_NONCONVERSABLE);
            return;
        }
        Conversation conversation = new ConversationFactory(plugin)
                .withFirstPrompt(new GroupControlPrompt(plugin, issuer))
                .withEscapeSequence("##")
                .withModality(false).buildConversation(conversable);
        conversation.begin();
    }

}
