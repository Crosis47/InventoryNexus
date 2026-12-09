package org.mvplugins.multiverse.inventories.commands;

import org.jetbrains.annotations.NotNull;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager;
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload;
import org.mvplugins.multiverse.inventories.internal.locale.message.Message;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Single;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import org.mvplugins.multiverse.inventories.dataimport.DataImportManager;
import org.mvplugins.multiverse.inventories.dataimport.DataImporter;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class MigrateCommand extends InventoriesCommand {
    private static final String PERMISSION = "inventorynexus.migrate";

    private final DataImportManager dataImportManager;
    private final CommandQueueManager commandQueueManager;

    @Inject
    MigrateCommand(
            @NotNull DataImportManager dataImportManager,
            @NotNull CommandQueueManager commandQueueManager
    ) {
        this.dataImportManager = dataImportManager;
        this.commandQueueManager = commandQueueManager;
    }

    @Subcommand("migrate")
    @Syntax("<source>")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@dataimporters")
    @Description("Import inventories using an enabled InventoryNexus importer for the specified source.")
    void onMigrateCommand(
            MVCommandIssuer issuer,

            @Single
            @Syntax("<source>")
            String pluginName) {

        dataImportManager.getImporter(pluginName)
                .onEmpty(() -> {
                    if (dataImportManager.getEnabledImporterNames().isEmpty()) {
                        issuer.sendError(MVInvi18n.MIGRATE_IMPORTERNOTINSTALLED);
                    } else {
                        issuer.sendError(MVInvi18n.MIGRATE_UNSUPPORTEDPLUGIN, replace("{plugin}").with(pluginName));
                    }
                })
                .peek(dataImporter -> {
                    if (!dataImporter.isEnabled()) {
                        issuer.sendError(MVInvi18n.MIGRATE_PLUGINNOTENABLED, replace("{plugin}").with(pluginName));
                        return;
                    }
                    commandQueueManager.addToQueue(CommandQueuePayload.issuer(issuer, PERMISSION)
                            .prompt(Message.of(MVInvi18n.MIGRATE_CONFIRMPROMPT, replace("{plugin}").with(pluginName)))
                            .action(() -> doDataImport(issuer, dataImporter)));
                });
    }

    void doDataImport(MVCommandIssuer issuer, DataImporter dataImporter) {
        if (dataImporter.importData()) {
            issuer.sendInfo(MVInvi18n.MIGRATE_SUCCESS, replace("{plugin}").with(dataImporter.getPluginName()));
        } else {
            issuer.sendError(MVInvi18n.MIGRATE_FAILED, replace("{plugin}").with(dataImporter.getPluginName()));
        }
    }
}
