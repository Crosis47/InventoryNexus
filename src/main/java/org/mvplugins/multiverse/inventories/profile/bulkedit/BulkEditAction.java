package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.ApiStatus;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

@ApiStatus.Experimental
public sealed abstract class BulkEditAction<K> permits GlobalProfileClearAction, PlayerScopeAction, PlayerProfileAction {

    protected final MultiverseInventories inventories;
    protected final ProfileDataSource profileDataSource;
    protected final GlobalProfileKey[] globalProfileKeys;

    BulkEditAction(MultiverseInventories inventories, GlobalProfileKey[] globalProfileKeys) {
        this.inventories = inventories;
        this.profileDataSource = inventories.getServiceLocator().getService(ProfileDataSource.class);
        this.globalProfileKeys = globalProfileKeys;
    }

    public CompletableFuture<BulkEditResult> execute() {
        BulkEditResult bulkEditResult = new BulkEditResult();
        List<K> targetKeys = aggregateKeys();
        Set<Player> onlinePlayers = java.util.concurrent.ConcurrentHashMap.newKeySet();
        return CompletableFuture.allOf(targetKeys.stream()
                .map(key -> {
                    Player player = playerKey(key).getOnlinePlayer();
                    boolean refresh = player != null && isOnlinePlayerAffected(key, player);
                    return performAction(key)
                            .thenRun(() -> {
                                bulkEditResult.incrementSuccess();
                                if (refresh) {
                                    onlinePlayers.add(player);
                                }
                            })
                            .exceptionally(throwable -> {
                                bulkEditResult.incrementFailure();
                                throwable.printStackTrace();
                                return null;
                            });
                })
                .toArray(CompletableFuture[]::new))
                .thenRun(() ->
                        Bukkit.getScheduler().runTask(inventories, () -> {
                            var history = inventories.getServiceLocator().getService(InventoryHistory.class);
                            onlinePlayers.forEach(player -> {
                                history.capture(player, HistoryTrigger.ADMIN_EDIT);
                                updateOnlinePlayerNow(player);
                            });
                        }))
                .thenApply(ignore -> bulkEditResult);
    }

    protected abstract List<K> aggregateKeys();

    protected abstract CompletableFuture<Void> performAction(K key);

    protected abstract GlobalProfileKey playerKey(K key);

    protected boolean isOnlinePlayerAffected(K key, Player player) {
        return playerKey(key).getPlayerUUID().equals(player.getUniqueId());
    }

    protected abstract void updateOnlinePlayerNow(Player player);

    public Map<String, List<String>> getActionSummary() {
        return Map.of("Players", Arrays.stream(globalProfileKeys)
                .map(GlobalProfileKey::getPlayerName)
                .toList());
    }
}
