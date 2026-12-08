package org.mvplugins.multiverse.inventories.commands;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.internal.utils.REPatterns;
import org.mvplugins.multiverse.inventories.command.ProfileWorld;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import co.aikar.commands.annotation.Syntax;
import jakarta.inject.Inject;
import io.vavr.control.Try;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.util.MVInvi18n;
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider;
import org.mvplugins.multiverse.inventories.view.InventoryCommands;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletionException;

import static org.mvplugins.multiverse.inventories.internal.locale.message.MessageReplacement.replace;

@Service
final class GiveCommand extends InventoriesCommand {

    private final MultiverseInventories inventories;
    private final InventoryDataProvider inventoryDataProvider;

    @Inject
    GiveCommand(
            @NotNull MultiverseInventories inventories,
            @NotNull InventoryDataProvider inventoryDataProvider
    ) {
        this.inventories = inventories;
        this.inventoryDataProvider = inventoryDataProvider;
    }

    private static final String PERMISSION = "inventorynexus.give";
    @Subcommand("give")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@players " +
            "@mvworlds:scope=both " +
            "@mvinvprofiletypes:checkPermissions=@mvinv-gamemode-profile-true|@materials:checkPermissions=@mvinv-gamemode-profile-false " +
            "@materials:checkPermissions=@mvinv-gamemode-profile-true|@range:64,checkPermissions=@mvinv-gamemode-profile-false " +
            "@range:64,checkPermissions=@mvinv-gamemode-profile-true|@empty " +
            "@empty")
    @Syntax("<player> <world> [gamemode] <item> [amount]")
    @Description("Give items to a player inventory.")
    void onGiveCommand(
            MVCommandIssuer issuer,

            @Syntax("<player>")
            OfflinePlayer player,

            @Syntax("<world>")
            ProfileWorld world,

            @Syntax("[gamemode]")
            ProfileType profileType,

            @Syntax("<item> [amount]")
            String item
    ) {
        ItemStack itemStack = parseItemFromString(issuer, item);
        if (itemStack == null) {
            return;
        }
        var sender = issuer.getIssuer();
        int requested = itemStack.getAmount();
        inventoryDataProvider.give(player, world.name(), profileType, itemStack,
                () -> sender.hasPermission(PERMISSION)
                        && (!(sender instanceof Player viewer) || InventoryCommands.sameSession(viewer)))
                .whenComplete((result, failure) -> {
                    Runnable report = () -> {
                        if (sender instanceof Player viewer && !InventoryCommands.sameSession(viewer)) {
                            return;
                        }
                        if (failure != null) {
                            reportFailure(issuer, failure);
                            return;
                        }
                        var key = result.accepted() == 0 ? MVInvi18n.GIVE_NOFIT
                                : result.accepted() < requested ? MVInvi18n.GIVE_PARTIAL : MVInvi18n.GIVE_SUCCESS;
                        issuer.sendInfo(key, replace("{player}").with(player.getName()),
                                replace("{amount}").with(result.accepted()), replace("{requested}").with(requested),
                                replace("{item}").with(itemStack.getType().getKey()), replace("{world}").with(world.name()));
                        if (result.result() == InventoryDataProvider.EditResult.SAVED_FOR_LOGIN) {
                            issuer.sendInfo(MVInvi18n.GIVE_SAVEDFORLOGIN);
                        } else if (result.result() == InventoryDataProvider.EditResult.LIVE_SAVE_DEFERRED) {
                            issuer.sendInfo(MVInvi18n.GIVE_SAVEDEFERRED);
                        }
                    };
                    if (Bukkit.isPrimaryThread()) {
                        report.run();
                    } else {
                        Bukkit.getScheduler().runTask(inventories, report);
                    }
                });
    }

    private void reportFailure(MVCommandIssuer issuer, Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        issuer.sendError(MVInvi18n.GIVE_FAILED, replace("{error}").with(failure.getMessage() == null
                ? failure.getClass().getSimpleName() : failure.getMessage()));
    }

    private @Nullable ItemStack parseItemFromString(MVCommandIssuer issuer, String item) {
        // Get amount
        int amount = 1;
        AtomicBoolean endIsAmount = new AtomicBoolean(false);
        int lastSpace = item.lastIndexOf(' ');
        if (lastSpace != -1) {
            String amountString = item.substring(lastSpace + 1);
            amount = Try.of(() -> Integer.parseInt(amountString))
                    .peek(ignore -> endIsAmount.set(true))
                    .getOrElse(1);
        }
        if (amount < 1) {
            issuer.sendError(MVInvi18n.GIVE_INVALIDAMOUNT);
            return null;
        }
        if (amount > 6400) {
            issuer.sendError(MVInvi18n.GIVE_AMOUNTTOOLARGE, replace("{amount}").with(6400));
            return null;
        }
        // Remove amount string from item
        if (endIsAmount.get()) {
            item = item.substring(0, lastSpace);
        }

        // Get material
        String[] split = REPatterns.get("\\[").split(item, 2);
        String itemName = split[0];
        Material material = Material.matchMaterial(itemName);
        if (material == null || material.isAir()) {
            issuer.sendError(MVInvi18n.GIVE_INVALIDMATERIAL, replace("{material}").with(split[0]));
            return null;
        }

        if (split.length < 2) {
            return new ItemStack(material, amount);
        }
        int requested = amount;
        return Try.of(() -> Bukkit.getItemFactory().createItemStack(material.getKey() + "[" + split[1]))
                .peek(stack -> stack.setAmount(requested))
                .onFailure(failure -> reportFailure(issuer, failure))
                .getOrNull();
    }
}
