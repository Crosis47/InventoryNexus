package org.mvplugins.multiverse.inventories.integration.vault;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

public final class VaultIntegration {

    private VaultIntegration() {
    }

    public static boolean hasProvider() {
        return provider() != null;
    }

    public static double getBalance(Player player) {
        var economy = provider();
        if (economy == null) {
            throw new IllegalStateException("The Vault economy provider is unavailable");
        }
        return economy.getBalance(player);
    }

    public static boolean setBalance(Player player, double balance) {
        var economy = provider();
        if (economy == null) {
            return false;
        }
        double difference = balance - economy.getBalance(player);
        if (difference == 0) {
            return true;
        }
        var response = difference < 0 ? economy.withdrawPlayer(player, -difference) : economy.depositPlayer(player, difference);
        return response.transactionSuccess();
    }

    private static Economy provider() {
        return Bukkit.getServicesManager().load(Economy.class);
    }
}
