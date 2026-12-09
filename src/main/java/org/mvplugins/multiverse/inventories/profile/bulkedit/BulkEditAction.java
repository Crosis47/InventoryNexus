package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.ApiStatus;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.handleshare.PersistingProfile;
import org.mvplugins.multiverse.inventories.handleshare.PlayerShareHandlingState;
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership;
import org.mvplugins.multiverse.inventories.handleshare.ReadOnlyShareHandler;
import org.mvplugins.multiverse.inventories.handleshare.ShareTransitionOutcome;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult.TargetOutcome;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.logging.Level;

import static org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult.Status.*;

@ApiStatus.Experimental
public sealed abstract class BulkEditAction<K> permits GlobalProfileClearAction, GlobalProfileModifyAction,
        PlayerScopeAction, PlayerProfileAction {

    protected final MultiverseInventories inventories;
    protected final ProfileDataSource profileDataSource;
    protected final GlobalProfileKey[] globalProfileKeys;

    BulkEditAction(MultiverseInventories inventories, GlobalProfileKey[] globalProfileKeys) {
        this.inventories = inventories;
        this.profileDataSource = inventories.getServiceLocator().getService(ProfileDataSource.class).forBulkEdit();
        this.globalProfileKeys = globalProfileKeys;
    }

    public CompletableFuture<BulkEditResult> execute() {
        var runner = inventories.getBulkEditRunner();
        var keys = aggregateKeys();
        var result = new BulkEditResult();
        return runner.enqueue(() -> {
            var batch = CompletableFuture.<Void>completedFuture(null);
            for (K key : keys) {
                batch = batch.thenCompose(ignored -> executeTarget(runner, key))
                        .thenAccept(result::addOutcome);
            }
            return batch.thenApply(ignored -> result.finish());
        });
    }

    private CompletableFuture<TargetOutcome> executeTarget(BulkEditRunner runner, K key) {
        if (runner.isClosed()) {
            return CompletableFuture.completedFuture(new TargetOutcome(key, NOT_STARTED));
        }
        var storage = runner.trackStorage(() -> performAction(key));
        return storage.handle((ignored, failure) -> {
            if (failure != null) {
                Throwable cause = failure;
                while (cause instanceof CompletionException && cause.getCause() != null) {
                    cause = cause.getCause();
                }
                if (cause instanceof GlobalProfileModifyAction.InvalidProperty invalid) {
                    return CompletableFuture.completedFuture(new TargetOutcome(key, INVALID_PROPERTY, invalid.getMessage()));
                }
                if (cause instanceof BulkEditRunner.NotStarted) {
                    return CompletableFuture.completedFuture(new TargetOutcome(key, NOT_STARTED));
                }
                return CompletableFuture.completedFuture(new TargetOutcome(key, failed(key, STORAGE_FAILED, failure)));
            }
            if (!canAffectLiveState()) {
                return CompletableFuture.completedFuture(new TargetOutcome(key, STORED));
            }
            return runner.onServerAsync(() -> refresh(runner, key))
                    .exceptionally(error -> failed(key, REFRESH_FAILED, error))
                    .thenApply(status -> new TargetOutcome(key, status));
        }).thenCompose(future -> future);
    }

    private BulkEditResult.Status failed(K key, BulkEditResult.Status status, Throwable failure) {
        inventories.getLogger().log(Level.WARNING, "Bulk edit " + status + " for " + key, failure);
        return status;
    }

    private CompletableFuture<BulkEditResult.Status> refresh(BulkEditRunner runner, K key) {
        var id = playerKey(key).getPlayerUUID();
        var player = Bukkit.getPlayer(id);
        if (player == null || !player.isOnline() || !id.equals(player.getUniqueId())) {
            return CompletableFuture.completedFuture(STORED);
        }
        var locator = inventories.getServiceLocator();
        var checkpoints = locator.getService(PlayerInventoryCheckpoints.class);
        var ownership = locator.getService(ProfileOwnership.class);
        var active = checkpoints.activeOwner(player);
        var owners = affectedOwners(key, player, active, ownership, checkpoints);
        if (owners.isEmpty()) {
            return CompletableFuture.completedFuture(STORED);
        }
        if (locator.getService(PlayerShareHandlingState.class).isTransitioning(player)) {
            throw new IllegalStateException("The player is transitioning between profiles");
        }
        var shares = new LinkedHashMap<ProfileKey, Shares>();
        owners.forEach((share, owner) -> shares.computeIfAbsent(owner, ignored -> Sharables.noneOf()).add(share));
        var routes = shares.entrySet().stream().map(entry -> new PersistingProfile(entry.getValue(), entry.getKey())).toList();
        var audit = locator.getService(InventoryHistory.class).capture(player, active.world(),
                ownership.policy().settings().type(active.mode()), active.mode().name(), HistoryTrigger.ADMIN_EDIT);
        try {
            return ReadOnlyShareHandler.refreshBulkEdit(inventories, player, routes,
                    () -> Bukkit.isPrimaryThread() && !runner.isClosed() && Bukkit.getPlayer(id) == player && player.isOnline()
                            && active.equals(checkpoints.activeOwner(player))
                            && owners.equals(affectedOwners(key, player, active, ownership, checkpoints)))
                    .thenCombine(audit, (outcome, ignored) -> {
                        if (outcome == ShareTransitionOutcome.VETOED) {
                            throw new IllegalStateException("Live refresh was cancelled by another plugin");
                        }
                        if (outcome != ShareTransitionOutcome.APPLIED) {
                            throw new IllegalStateException("No affected shares were refreshed");
                        }
                        return REFRESHED;
                    });
        } catch (RuntimeException failure) {
            return audit.handle((ignored, auditFailure) -> {
                if (auditFailure != null) {
                    failure.addSuppressed(auditFailure);
                }
                throw failure;
            });
        }
    }

    private Map<Sharable<?>, ProfileKey> affectedOwners(K key, Player player, PlayerInventoryCheckpoints.Owner active,
                                                         ProfileOwnership ownership, PlayerInventoryCheckpoints checkpoints) {
        var owners = new LinkedHashMap<Sharable<?>, ProfileKey>();
        ownership.policy().owners(player, active.world(), active.mode(), false)
                .forEach((share, routes) -> owners.put(share, routes.getLast()));
        checkpoints.savedInventoryOwners(player).ifPresent(saved -> saved.reads().keySet().forEach(share -> {
            var carried = saved.readOwner(share);
            if (carried == null) {
                owners.remove(share);
            } else {
                owners.put(share, carried);
            }
        }));
        owners.entrySet().removeIf(entry -> !affects(key, entry.getValue(), entry.getKey()));
        return owners;
    }

    protected abstract List<K> aggregateKeys();

    protected abstract CompletableFuture<Void> performAction(K key);

    protected abstract GlobalProfileKey playerKey(K key);

    protected boolean canAffectLiveState() {
        return true;
    }

    protected abstract boolean affects(K key, ProfileKey owner, Sharable<?> share);

    public Map<String, List<String>> getActionSummary() {
        return Map.of("Players", Arrays.stream(globalProfileKeys)
                .map(GlobalProfileKey::getPlayerName)
                .toList());
    }
}
