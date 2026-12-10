package org.mvplugins.multiverse.inventories.history;

import jakarta.inject.Inject;
import net.minidev.json.JSONValue;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.profile.InventoryProfileChange;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.util.PlayerStats;
import org.mvplugins.multiverse.inventories.view.InventoryCommands;
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider;
import org.mvplugins.multiverse.inventories.view.InventorySnapshot;
import org.mvplugins.multiverse.inventories.view.InventorySlots;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static org.mvplugins.multiverse.inventories.history.HistoryInventory.Section.ARMOR;
import static org.mvplugins.multiverse.inventories.history.HistoryInventory.Section.INVENTORY;
import static org.mvplugins.multiverse.inventories.history.HistoryInventory.Section.OFF_HAND;

/** Confirms a durable recovery snapshot before replacing a current inventory. */
@Service
final class SnapshotRestore {
    private static final List<HistoryInventory.Section> CARRIED = List.of(INVENTORY, ARMOR, OFF_HAND);

    private final InventoryHistory history;
    private final InventoryDataProvider data;
    private final PlayerInventoryCheckpoints checkpoints;
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();

    @Inject
    SnapshotRestore(InventoryHistory history, InventoryDataProvider data, PlayerInventoryCheckpoints checkpoints) {
        this.history = history;
        this.data = data;
        this.checkpoints = checkpoints;
    }

    static boolean allowed(Player viewer) {
        return InventoryCommands.canUse(viewer, InventoryAdminMenu.HISTORY_PERMISSION)
                && viewer.hasPermission(InventoryCommands.MODIFY_PERMISSION);
    }

    boolean canOffer(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot) {
        try {
            prepare(viewer, entry, snapshot);
            return true;
        } catch (InventoryProfileChange.Refused refused) {
            return false;
        }
    }

    Plan prepare(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot) {
        validatePermission(viewer);
        var target = Bukkit.getPlayer(entry.player());
        if (target == null || !target.isOnline()) {
            throw new InventoryProfileChange.Refused("The snapshot's player must be online for a live restore.");
        }
        var sections = EnumSet.noneOf(HistoryInventory.Section.class);
        CARRIED.stream().filter(snapshot::hasSection).forEach(sections::add);
        if (sections.isEmpty() || target.getGameMode() == GameMode.SPECTATOR) {
            throw new InventoryProfileChange.Refused("There is no compatible carried inventory to restore.");
        }
        var active = checkpoints.activeOwner(target);
        if (!active.world().equals(target.getWorld().getName()) || active.mode() != target.getGameMode()) {
            throw new InventoryProfileChange.Refused("The target's carried inventory belongs to a different world or mode.");
        }
        var plan = new Plan(entry, snapshot, target, target.getWorld(), target.getGameMode(), sections);
        validateCurrentOwners(plan);
        return plan;
    }

    CompletableFuture<Result> restore(Player viewer, Plan plan) {
        try {
            validatePermission(viewer);
            validateTarget(plan);
            if (!pending.add(plan.entry().player())) {
                throw new InventoryProfileChange.Refused("A restore is already in progress for this player.");
            }
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
        return data.load(plan.target(), plan.world().getName())
                .thenCompose(snapshot -> protectAndRestore(viewer, plan, snapshot))
                .whenComplete((result, failure) -> pending.remove(plan.entry().player()));
    }

    private CompletableFuture<Result> protectAndRestore(Player viewer, Plan plan, InventorySnapshot live) {
        validatePermission(viewer);
        validateTarget(plan);
        data.validateLiveRestore(live);
        var currentOwners = validateCurrentOwners(plan);
        validateOwners(plan, section -> {
            var owner = live.liveOwners().get(section.share());
            return owner == null ? null : List.of(InventoryHistory.ownerIdentity(owner));
        });
        var original = InventorySlots.of(live.data());
        var snapshot = plan.contents();
        var replacement = new InventorySlots(
                plan.sections().contains(INVENTORY) ? snapshot.copySection(INVENTORY, PlayerStats.INVENTORY_SIZE) : original.contents(),
                plan.sections().contains(ARMOR) ? snapshot.copySection(ARMOR, PlayerStats.ARMOR_SIZE) : original.armor(),
                plan.sections().contains(OFF_HAND) ? snapshot.copySection(OFF_HAND, 1)[0] : original.offHand());

        var backupSections = EnumSet.noneOf(HistoryInventory.Section.class);
        for (var section : HistoryInventory.Section.values()) {
            var liveOwner = live.liveOwners().get(section.share());
            if (liveOwner != null && List.of(InventoryHistory.ownerIdentity(liveOwner)).equals(currentOwners.get(section))) {
                backupSections.add(section);
            }
        }
        var before = HistoryInventory.capture(plan.target(), backupSections).detached();
        return history.saveBeforeRestore(plan.target(), live.liveOwners(), before)
                .exceptionallyCompose(failure -> CompletableFuture.failedFuture(
                        new IllegalStateException("Could not save the pre-restore snapshot.", failure)))
                .thenCompose(id -> data.restoreLive(live, replacement, () -> {
                    validatePermission(viewer);
                    validateTarget(plan);
                    validateCurrentOwners(plan);
                    var current = HistoryInventory.capture(plan.target(), plan.sections());
                    if (!before.sameSections(current, plan.sections())) {
                        throw new InventoryProfileChange.Refused("The target's items changed while the backup was saving. Review the current inventory and retry.");
                    }
                }).thenApply(outcome -> new Result(id, outcome)).exceptionallyCompose(failure -> CompletableFuture.failedFuture(
                        new InventoryProfileChange.Refused(reason(failure) + " Pre-restore snapshot #" + id + " was saved."))));
    }

    private static void validatePermission(Player viewer) {
        if (!allowed(viewer)) {
            throw new InventoryProfileChange.Refused("Restoring requires both inventory history and inventory edit permissions.");
        }
    }

    private static void validateTarget(Plan plan) {
        if (!InventoryCommands.sameSession(plan.target()) || !plan.target().getWorld().equals(plan.world())
                || plan.target().getGameMode() != plan.mode()) {
            throw new InventoryProfileChange.Refused("The target player changed session, world or mode. Reopen the snapshot and retry.");
        }
    }

    private static void validateOwners(Plan plan, Function<HistoryInventory.Section, List<List<String>>> current) {
        Object layout = JSONValue.parse(plan.entry().owners());
        for (var section : plan.sections()) {
            var owner = current.apply(section);
            if (owner == null || !(layout instanceof Map<?, ?> map)
                    || !owner.equals(map.get(section.name()))) {
                throw new InventoryProfileChange.Refused("The snapshot and the target's current inventory must have the same profile owners.");
            }
        }
    }

    private Map<HistoryInventory.Section, List<List<String>>> validateCurrentOwners(Plan plan) {
        var current = history.currentOwners(plan.target());
        validateOwners(plan, current::get);
        return current;
    }

    static String reason(Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null) {
            error = error.getCause();
        }
        return error.getMessage() == null ? "Inventory restore failed." : error.getMessage();
    }

    record Plan(HistoryStore.Entry entry, HistoryInventory contents, Player target, World world, GameMode mode,
                Set<HistoryInventory.Section> sections) {
    }

    record Result(long backup, InventoryDataProvider.EditResult outcome) {
    }
}
