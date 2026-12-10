package org.mvplugins.multiverse.inventories.handleshare;

import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.destination.LastLocationService;
import org.mvplugins.multiverse.inventories.event.ReadOnlyShareHandlingEvent;
import org.mvplugins.multiverse.inventories.event.ShareHandlingEvent;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.data.ProfileDataSnapshot;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.InventoryProfileChange;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints.Owner;
import org.bukkit.inventory.ItemStack;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;
import org.mvplugins.multiverse.inventories.view.InventorySlots;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

public final class ReadOnlyShareHandler extends ShareHandler {

    private static final List<Sharable<?>> SEASON_DEFAULTS = List.of(
            Sharables.INVENTORY, Sharables.ARMOR, Sharables.OFF_HAND, Sharables.ENDER_CHEST, Sharables.POTIONS,
            Sharables.MAX_HEALTH, Sharables.LEVEL, Sharables.EXPERIENCE, Sharables.TOTAL_EXPERIENCE,
            Sharables.FOOD_LEVEL, Sharables.SATURATION, Sharables.EXHAUSTION,
            Sharables.MAXIMUM_AIR, Sharables.REMAINING_AIR, Sharables.FALL_DISTANCE, Sharables.FIRE_TICKS);

    private final String world;
    private final ProfileType mode;
    private SavedInventoryOwners carried;
    private List<PersistingProfile> editedOwners;
    private Map<String, Map<Integer, String>> editedSlots;
    private BooleanSupplier refreshStillCurrent;
    private Location bulkLocation;
    private boolean seasonalReset;
    private boolean seasonalDefaultsApplied;

    public ReadOnlyShareHandler(MultiverseInventories inventories, Player player) {
        this(inventories, player, player.getWorld().getName(), ProfileTypes.forPlayer(player));
    }

    private ReadOnlyShareHandler(MultiverseInventories inventories, Player player, String world, ProfileType mode) {
        super(inventories, player);
        this.world = world;
        this.mode = mode;
    }

    public static List<PersistingProfile> owners(MultiverseInventories inventories, Player player, String world, ProfileType mode) {
        var handler = new ReadOnlyShareHandler(inventories, player, world, mode);
        handler.prepareProfiles();
        return List.copyOf(handler.affectedProfiles.getReadProfiles());
    }

    public static ShareTransitionOutcome restoreAfterPolicyChange(MultiverseInventories inventories, Player player,
                                                                   SavedInventoryOwners carried) {
        var handler = new ReadOnlyShareHandler(inventories, player);
        handler.carried = carried;
        return handler.loadCurrentProfile();
    }

    public static ShareTransitionOutcome startSeason(MultiverseInventories inventories, Player player) {
        var handler = new ReadOnlyShareHandler(inventories, player);
        handler.seasonalReset = true;
        var outcome = handler.loadCurrentProfile();
        if (outcome != ShareTransitionOutcome.VETOED) {
            handler.resetSeasonalDefaults();
            var world = player.getWorld();
            var spawn = world.getSpawnLocation();
            if (!spawn.equals(player.getLocation()) && (!player.teleport(spawn, TeleportCause.PLUGIN)
                    || !world.equals(player.getWorld()))) {
                throw new IllegalStateException("Could not move the player to their world spawn for the seasonal reset");
            }
        }
        return outcome;
    }

    private ShareTransitionOutcome loadCurrentProfile() {
        var checkpoints = inventories.getServiceLocator().getService(PlayerInventoryCheckpoints.class);
        return handleProfileSwitch(checkpoints.activeOwner(player), new Owner(world, player.getGameMode()));
    }

    public ShareTransitionOutcome loadPendingProfile(Owner source, Owner destination) {
        return handleProfileSwitch(source, destination, false);
    }

    private void resetSeasonalDefaults() {
        if (seasonalDefaultsApplied) {
            return;
        }
        var defaults = new ProfileDataSnapshot();
        for (var share : SEASON_DEFAULTS) {
            share.getHandler().updatePlayer(player, defaults);
        }
        player.setHealth(player.getAttribute(Attribute.MAX_HEALTH).getValue());
        player.setAbsorptionAmount(0);
        player.setRespawnLocation(null);
        player.setItemOnCursor(null);
        seasonalDefaultsApplied = true;
    }

    /** Reloads only the active shares affected by a confirmed bulk edit. */
    public static CompletableFuture<ShareTransitionOutcome> refreshBulkEdit(MultiverseInventories inventories, Player player,
                                                                             List<PersistingProfile> routes,
                                                                             BooleanSupplier stillCurrent) {
        var handler = new ReadOnlyShareHandler(inventories, player);
        handler.editedOwners = routes;
        handler.refreshStillCurrent = stillCurrent;
        return handler.handleSharingWithOutcome().thenCompose(handler::refreshBulkLocation);
    }

    private CompletableFuture<ShareTransitionOutcome> refreshBulkLocation(ShareTransitionOutcome outcome) {
        if (bulkLocation == null || bulkLocation.equals(player.getLocation())) {
            return CompletableFuture.completedFuture(outcome);
        }
        var locations = inventories.getServiceLocator().getService(LastLocationService.class);
        return locations.teleport(player, bulkLocation, false, refreshStillCurrent).thenApply(moved -> {
            if (!moved) {
                throw new IllegalStateException("The stored location could not be applied during the bulk edit refresh");
            }
            return outcome;
        });
    }

    /** Replays edits to the carried source before any world, mode or policy handoff. */
    public static ShareTransitionOutcome reloadEditedInventory(MultiverseInventories inventories, Player player,
                                                                 SavedInventoryOwners source, Map<String, Map<Integer, String>> pending) {
        var routes = new LinkedHashMap<ProfileKey, Shares>();
        for (var share : InventorySlots.SHARES) {
            var key = source.readOwner(share);
            if (key != null && pending.containsKey(InventoryProfileChange.reloadToken(key, share))) {
                routes.computeIfAbsent(key, ignored -> Sharables.noneOf()).add(share);
            }
        }
        if (routes.isEmpty()) {
            return ShareTransitionOutcome.UNCHANGED;
        }
        var handler = new ReadOnlyShareHandler(inventories, player);
        handler.editedSlots = pending;
        handler.editedOwners = routes.entrySet().stream()
                .map(entry -> new PersistingProfile(entry.getValue(), entry.getKey())).toList();
        return handler.handleSharingWithOutcome().join();
    }

    @Override
    protected CompletableFuture<PlayerProfile> loadIncoming(ProfileKey key) {
        if (editedSlots == null) {
            return super.loadIncoming(key);
        }
        // Clearing the final off-hand item can leave its stored record empty.
        return profileDataStore.findPlayerProfile(key).thenApply(result -> result.orElseGet(() -> PlayerProfile.newProfile(key)));
    }

    @Override
    protected List<PlayerProfile> prepareIncoming(List<PersistingProfile> routes, List<PlayerProfile> stored) {
        if (refreshStillCurrent != null && !refreshStillCurrent.getAsBoolean()) {
            throw new IllegalStateException("The active profile changed during the bulk edit refresh");
        }
        if (editedSlots == null) {
            return stored;
        }
        var prepared = new ArrayList<PlayerProfile>(routes.size());
        boolean original = true;
        boolean applied = true;
        for (int index = 0; index < routes.size(); index++) {
            var route = routes.get(index);
            var carried = PlayerProfile.newProfile(route.getProfileKey());
            for (var share : route.getShares()) {
                share.getHandler().updateProfile(carried, player);
                var slots = editedSlots.get(InventoryProfileChange.reloadToken(route.getProfileKey(), share));
                var replay = InventoryProfileChange.replay(share, carried.get(share), stored.get(index).get(share), slots);
                original &= replay.original();
                applied &= replay.applied();
                carried.getData().put(share, replay.value());
            }
            prepared.add(carried);
        }
        if (!original && !applied) {
            throw new InventoryProfileChange.Refused(
                    "Carried items conflict with the pending offline edit. Resolve the affected profile before login.");
        }
        return prepared;
    }

    @Override
    protected void applyIncoming(PersistingProfile route, PlayerProfile incoming) {
        if (seasonalReset) {
            // Reads and the transition veto have completed before touching the player's old state.
            resetSeasonalDefaults();
            var shares = Sharables.fromShares(route.getShares());
            shares.remove(Sharables.LAST_LOCATION);
            route = new PersistingProfile(shares, route.getProfileKey());
        }
        if (refreshStillCurrent != null && route.getShares().contains(Sharables.LAST_LOCATION)) {
            var shares = Sharables.fromShares(route.getShares());
            shares.remove(Sharables.LAST_LOCATION);
            bulkLocation = incoming.get(Sharables.LAST_LOCATION);
            route = new PersistingProfile(shares, route.getProfileKey());
        }
        super.applyIncoming(route, incoming);
    }

    @Override
    protected void prepareProfiles() {
        if (editedOwners != null) {
            affectedProfiles.addResolvedProfiles(editedOwners, true);
            return;
        }
        var policy = ownership.policy();
        var reads = policy.profiles(player, world, mode, false);
        if (carried == null) {
            affectedProfiles.addResolvedProfiles(reads, true);
            return;
        }
        var destination = SavedInventoryOwners.capture(policy, player, world, player.getGameMode());
        var changed = carried.changedReads(destination);
        var writes = new LinkedHashMap<ProfileKey, Shares>();
        for (var share : changed) {
            var source = carried.recoveryOwner(share);
            if (source != null && !source.equals(destination.readOwner(share))) {
                writes.computeIfAbsent(source, ignored -> Sharables.noneOf()).add(share);
            } else if (hasCarriedItems(share)) {
                throw new IllegalStateException("No separate outgoing profile can secure " + share.getNames()[0]
                        + " for " + player.getName() + " during the policy change");
            }
        }
        affectedProfiles.addResolvedProfiles(writes.entrySet().stream()
                .map(entry -> new PersistingProfile(entry.getValue(), entry.getKey())).toList(), false);
        affectedProfiles.addResolvedProfiles(reads.stream().map(profile -> {
            var shares = Sharables.fromShares(profile.getShares());
            shares.retainAll(changed);
            return new PersistingProfile(shares, profile.getProfileKey());
        }).toList(), true);
    }

    private boolean hasCarriedItems(Sharable<?> share) {
        var snapshot = new ProfileDataSnapshot();
        share.getHandler().updateProfile(snapshot, player);
        return switch (snapshot.get(share)) {
            case ItemStack item -> !item.isEmpty();
            case ItemStack[] items -> Arrays.stream(items).anyMatch(item -> item != null && !item.isEmpty());
            case null, default -> false;
        };
    }

    @Override
    protected ShareHandlingEvent createEvent() {
        return new ReadOnlyShareHandlingEvent(player, affectedProfiles);
    }
}
