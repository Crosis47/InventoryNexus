package org.mvplugins.multiverse.inventories.commands.bulkedit;

import org.bukkit.Bukkit;
import org.jetbrains.annotations.ApiStatus;
import org.jvnet.hk2.annotations.Contract;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.utils.StringFormatter;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.mvplugins.multiverse.inventories.commands.InventoriesCommand;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditAction;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;

import java.util.function.Consumer;
import java.util.logging.Level;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;
import static org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult.Status.*;

@Contract
@ApiStatus.Internal
public abstract class BulkEditCommand extends InventoriesCommand {

    protected final BulkEditCreator bulkEditCreator;

    @Inject
    protected BulkEditCommand(BulkEditCreator bulkEditCreator) {
        this.bulkEditCreator = bulkEditCreator;
    }

    protected void outputActionSummary(MVCommandIssuer issuer, BulkEditAction<?> bulkEditAction) {
        issuer.sendMessage(MVInvi18n.BULKEDIT_SUMMARY);
        bulkEditAction.getActionSummary().forEach((key, value) -> {
            Object valueSummary = value.size() > 10
                    ? value.size()
                    : StringFormatter.join(value, ", ");
            issuer.sendMessage(MVInvi18n.BULKEDIT_SUMMARYENTRY,
                    replace("{key}").with(key),
                    replace("{value}").with(valueSummary));
        });

    }

    protected void runBulkEditAction(MVCommandIssuer issuer, BulkEditAction<?> bulkEditAction) {
        runBulkEditAction(issuer, bulkEditAction, result -> outputResult(issuer, result));
    }

    protected void runBulkEditAction(MVCommandIssuer issuer, BulkEditAction<?> bulkEditAction,
                                     Consumer<BulkEditResult> outputResult) {
        issuer.sendMessage(MVInvi18n.BULKEDIT_STARTING);
        var plugin = (MultiverseInventories) issuer.getManager().getPlugin();
        bulkEditAction.execute()
                .whenComplete((result, failure) -> {
                    Runnable report = () -> {
                        if (failure == null) {
                            outputResult.accept(result);
                        } else {
                            plugin.getLogger().log(Level.WARNING, "Could not complete the bulk edit", failure);
                            issuer.sendError(MVInvi18n.BULKEDIT_FAILED);
                        }
                    };
                    if (Bukkit.isPrimaryThread()) {
                        report.run();
                        return;
                    }
                    plugin.getBulkEditRunner().onServer(() -> {
                        report.run();
                        return null;
                    }).exceptionally(rejected -> {
                        plugin.getLogger().log(Level.WARNING, result == null ? "Bulk edit ended with an error"
                                : "Bulk edit ended with " + result.getSuccessCount() + " succeeded and "
                                + result.getFailureCount() + " failed or stopped targets", failure == null ? rejected : failure);
                        return null;
                    });
                });
    }

    protected void outputResult(MVCommandIssuer issuer, BulkEditResult bulkEditResult) {
        issuer.sendMessage(MVInvi18n.BULKEDIT_SUCCESSCOUNT,
                replace("{count}").with(bulkEditResult.getSuccessCount()));
        if (bulkEditResult.getCount(STORAGE_FAILED) > 0) {
            issuer.sendError(MVInvi18n.BULKEDIT_FAILURECOUNT,
                    replace("{count}").with(bulkEditResult.getCount(STORAGE_FAILED)));
        }
        if (bulkEditResult.getCount(REFRESH_FAILED) > 0) {
            issuer.sendError(MVInvi18n.BULKEDIT_REFRESHFAILED,
                    replace("{count}").with(bulkEditResult.getCount(REFRESH_FAILED)));
        }
        if (bulkEditResult.getCount(NOT_STARTED) > 0) {
            issuer.sendError(MVInvi18n.BULKEDIT_NOTSTARTED,
                    replace("{count}").with(bulkEditResult.getCount(NOT_STARTED)));
        }
        issuer.sendMessage(MVInvi18n.BULKEDIT_COMPLETEDTIME,
                replace("{milliseconds}").with("%.4f".formatted(bulkEditResult.getTimeTaken())));
    }
}
