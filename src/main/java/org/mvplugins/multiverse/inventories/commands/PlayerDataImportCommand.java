package org.mvplugins.multiverse.inventories.commands;

import org.bukkit.World;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class PlayerDataImportCommand extends InventoriesCommand {

    private static final String IMPORTER_DOWNLOAD_URL = "https://modrinth.com/project/multiverse-inventoriesimporter/";
    private static final String IMPORTER_LEARN_MORE_URL = "https://mvplugins.org/inventories/how-to/import-playerdata/";

    @Subcommand("playerdata import")
    @Syntax("<world>")
    @CommandPermission("inventorynexus.importplayerdata")
    @CommandCompletion("@worldwithplayerdata")
    @Description("Show availability information for vanilla player-data import.")
    void onCommand(MVCommandIssuer issuer, World world) {
        issuer.sendError(MVInvi18n.PLAYERDATAIMPORT_IMPORTERNOTINSTALLED);
        issuer.sendInfo(MVInvi18n.PLAYERDATAIMPORT_DOWNLOADLINK, replace("{url}").with(IMPORTER_DOWNLOAD_URL));
        issuer.sendInfo(MVInvi18n.PLAYERDATAIMPORT_LEARNMORE, replace("{url}").with(IMPORTER_LEARN_MORE_URL));
    }
}
