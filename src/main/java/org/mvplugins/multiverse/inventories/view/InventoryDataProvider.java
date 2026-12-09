package org.mvplugins.multiverse.inventories.view;

import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.handleshare.PlayerShareHandlingState;
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.profile.InventoryProfileChange;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.util.PlayerStats;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

/** Loads inventory snapshots and commits changes to their captured owners. */
@ApiStatus.Experimental
@ApiStatus.AvailableSince("5.2")
@Service
public final class InventoryDataProvider {

    private static final List<Sharable<?>> DISPLAY = List.of(Sharables.INVENTORY, Sharables.ARMOR, Sharables.OFF_HAND, Sharables.ENDER_CHEST,
            Sharables.HEALTH, Sharables.MAX_HEALTH, Sharables.LEVEL, Sharables.EXPERIENCE, Sharables.FOOD_LEVEL,
            Sharables.SATURATION, Sharables.LAST_LOCATION);

    private final ProfileDataSource source;
    private final MultiverseInventories plugin;
    private final ProfileOwnership ownership;
    private final PlayerInventoryCheckpoints checkpoints;
    private final PlayerShareHandlingState transitions;
    private final InventoryHistory history;
    private final WorldGroupManager groups;

    @Inject
    InventoryDataProvider(ProfileDataSource source, MultiverseInventories plugin, ProfileOwnership ownership,
                          PlayerInventoryCheckpoints checkpoints, PlayerShareHandlingState transitions,
                          InventoryHistory history, WorldGroupManager groups) {
        this.source = source;
        this.plugin = plugin;
        this.ownership = ownership;
        this.checkpoints = checkpoints;
        this.transitions = transitions;
        this.history = history;
        this.groups = groups;
    }

    @ApiStatus.AvailableSince("5.2")
    public CompletableFuture<PlayerInventoryData> loadPlayerInventoryData(@NotNull OfflinePlayer target,
                                                                          @NotNull String world) {
        return load(target, world, null).thenApply(InventorySnapshot::data);
    }

    public CompletableFuture<InventorySnapshot> load(OfflinePlayer target, String world) {
        return load(target, world, null);
    }

    CompletableFuture<InventorySnapshot> loadKnownWorld(OfflinePlayer target, String world) {
        return onServer(() -> resolveWorld(world)).thenCompose(future -> future)
                .thenCompose(canonical -> load(target, canonical, null));
    }

    public CompletableFuture<List<ProfileKey>> listProfiles(GlobalProfileKey target) {
        // Scan sequentially so a server with many worlds does not fill the storage queue in one click.
        return onServer(() -> {
            var allowed = Set.copyOf(ProfileTypes.getApplicableTypes());
            var online = target.getOnlinePlayer();
            var profiles = new HashSet<ProfileKey>();
            if (online != null) {
                liveRoutes(online).values().stream().filter(key -> allowed.contains(key.getProfileType()))
                        .forEach(profiles::add);
            }
            return listStoredProfiles(target, ContainerType.GROUP, allowed, profiles)
                    .thenCompose(ignored -> listStoredProfiles(target, ContainerType.WORLD, allowed, profiles))
                    .thenApply(ignored -> List.copyOf(profiles));
        }).thenCompose(future -> future);
    }

    private CompletableFuture<Void> listStoredProfiles(GlobalProfileKey target, ContainerType type,
                                                       Set<ProfileType> allowed, Set<ProfileKey> result) {
        return source.listContainerDataNamesAsync(type).thenCompose(names -> {
            var scan = CompletableFuture.<Void>completedFuture(null);
            for (String name : names) {
                var scope = ProfileScope.of(type, name, target);
                scan = scan.thenCompose(ignored -> source.listStoredProfileTypes(scope)).thenAccept(types ->
                        types.forEach(id -> ProfileTypes.forName(id).filter(allowed::contains)
                                .forEach(profileType -> result.add(scope.forProfileType(profileType)))));
            }
            return scan;
        });
    }

    /** Loads a selected group or the effective inventory for a selected world and mode. */
    public CompletableFuture<InventorySnapshot> loadProfile(ProfileKey profile) {
        return onServer(() -> beginLoad(profile.getOfflinePlayer(), profile.getDataName(), profile.getProfileType(),
                profile)).thenCompose(future -> future);
    }

    public boolean hasWorldOwnedData(ProfileKey world) {
        var owners = layout(ownership.policy(), world.getOfflinePlayer(), world.getDataName(), world.getProfileType()).owners();
        return DISPLAY.stream().map(owners::get).anyMatch(key -> key != null && key.getContainerType() == ContainerType.WORLD);
    }

    private CompletableFuture<String> resolveWorld(String world) {
        return knownWorld(world).map(CompletableFuture::completedFuture).orElseGet(() ->
                source.listContainerDataNamesAsync(ContainerType.WORLD).thenApply(names -> names.stream()
                        .filter(name -> name.equalsIgnoreCase(world)).findFirst()
                        .orElseThrow(() -> new InventoryProfileChange.Refused("Unknown world: " + world))));
    }

    private Optional<String> knownWorld(String world) {
        return Bukkit.getWorlds().stream().map(org.bukkit.World::getName)
                .filter(name -> name.equalsIgnoreCase(world)).findFirst()
                .or(() -> groups.getGroups().stream().flatMap(group -> group.getConfigWorlds().stream())
                        .filter(name -> name.equalsIgnoreCase(world)).findFirst());
    }

    private CompletableFuture<InventorySnapshot> load(OfflinePlayer target, String world, ProfileType requested) {
        return onServer(() -> beginLoad(target, knownWorld(world).orElse(world), requested, null)).thenCompose(future -> future);
    }

    private CompletableFuture<InventorySnapshot> beginLoad(OfflinePlayer target, String world, ProfileType requested,
                                                           ProfileKey profile) {
        var policy = ownership.policy();
        var online = Bukkit.getPlayer(target.getUniqueId());
        var active = online == null ? null : checkpoints.activeOwner(online);
        var physical = physicalOwner(online);
        if (online == null && checkpoints.hasQuitCustody(target.getUniqueId())) {
            return CompletableFuture.failedFuture(new InventoryProfileChange.Refused("The player's inventory save is unfinished. Retry shortly."));
        }
        if (online != null && transitions.isTransitioning(online)) {
            return CompletableFuture.failedFuture(InventoryProfileChange.conflict());
        }
        var liveRoutes = online == null ? Map.<Sharable<?>, ProfileKey>of() : liveRoutes(online);
        var liveData = new HashMap<Sharable<?>, Object>();
        if (online != null) {
            var inv = online.getInventory();
            liveData.put(Sharables.INVENTORY, InventorySlots.copy(inv.getStorageContents(), 36));
            liveData.put(Sharables.ARMOR, InventorySlots.copy(inv.getArmorContents(), 4));
            liveData.put(Sharables.OFF_HAND, InventorySlots.copy(inv.getItemInOffHand()));
            liveData.put(Sharables.ENDER_CHEST, InventorySlots.read(online, Sharables.ENDER_CHEST));
            liveData.put(Sharables.HEALTH, online.getHealth());
            liveData.put(Sharables.MAX_HEALTH, online.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue());
            liveData.put(Sharables.LEVEL, online.getLevel());
            liveData.put(Sharables.EXPERIENCE, online.getExp());
            liveData.put(Sharables.FOOD_LEVEL, online.getFoodLevel());
            liveData.put(Sharables.SATURATION, online.getSaturation());
            liveData.put(Sharables.LAST_LOCATION, online.getLocation());
        }
        if (profile != null && profile.getContainerType() == ContainerType.GROUP) {
            var configured = configuredShares(policy, target, profile);
            return source.findPlayerProfile(profile).thenCompose(stored -> onServer(() -> {
                var owners = new HashMap<Sharable<?>, ProfileKey>();
                var values = new HashMap<Sharable<?>, Object>();
                boolean hasLive = false;
                boolean hasStored = false;
                for (var share : DISPLAY) {
                    if (profile.equals(liveRoutes.get(share))) {
                        hasLive = true;
                        owners.put(share, profile);
                        values.put(share, liveData.get(share));
                    } else if (stored.isPresent()) {
                        var value = stored.get().get(share);
                        if (value != null || configured.contains(share)) {
                            hasStored = true;
                            owners.put(share, profile);
                            values.put(share, value);
                        }
                    }
                }
                var status = status(hasLive, hasStored);
                return new InventorySnapshot(target.getUniqueId(), world, requested, Map.copyOf(owners), liveRoutes,
                        online, active, physical, false, data(values, status, requested,
                        policy.settings().optionalShares().contains(Sharables.LAST_LOCATION)), profile);
            }));
        }
        if (active != null && (requested != null || !ProfileTypes.SPECTATOR.equals(policy.settings().type(active.mode())))
                && (active.world().equalsIgnoreCase(world) || online.getWorld().getName().equalsIgnoreCase(world))
                && (requested == null || requested.equals(policy.settings().type(active.mode())))) {
            var layout = new Layout(policy.settings().type(active.mode()), liveRoutes);
            return CompletableFuture.completedFuture(new InventorySnapshot(target.getUniqueId(), world, layout.type(),
                    layout.owners(), liveRoutes, online, active, physical, true,
                    data(liveData, InventoryStatus.LIVE_INVENTORY, layout.type(), true), profile));
        }

        var layouts = requested == null
                ? List.of(GameMode.SURVIVAL, GameMode.CREATIVE, GameMode.ADVENTURE).stream()
                    .map(policy.settings()::type).distinct().map(type -> layout(policy, target, world, type)).toList()
                : List.of(layout(policy, target, world, requested));
        var reads = new ProfileReads(liveRoutes);
        var selected = selectLayout(layouts, reads, liveData, 0);
        return selected.thenCompose(layout -> reads.load(layout, DISPLAY).thenCompose(profiles -> onServer(() -> {
            var values = new HashMap<Sharable<?>, Object>();
            for (var share : DISPLAY) {
                var key = layout.owners().get(share);
                values.put(share, key == null ? null : key.equals(liveRoutes.get(share))
                        ? liveData.get(share) : profiles.get(key).map(stored -> stored.get(share)).orElse(null));
            }
            boolean hasLive = DISPLAY.stream().anyMatch(share ->
                    layout.owners().containsKey(share) && layout.owners().get(share).equals(liveRoutes.get(share)));
            boolean hasStored = profiles.values().stream().anyMatch(Optional::isPresent);
            var status = status(hasLive, hasStored);
            return new InventorySnapshot(target.getUniqueId(), world, layout.type(), layout.owners(), liveRoutes,
                    online, active, physical, false, data(values, status, layout.type(),
                    policy.settings().optionalShares().contains(Sharables.LAST_LOCATION)), profile);
        })));
    }

    private Set<Sharable<?>> configuredShares(ProfileOwnership.Policy policy, OfflinePlayer target, ProfileKey profile) {
        var worlds = new HashSet<String>();
        var group = groups.getGroup(profile.getDataName());
        if (group != null) {
            worlds.addAll(group.getApplicableWorlds());
            Bukkit.getWorlds().forEach(world -> worlds.add(world.getName()));
        }
        var shares = new HashSet<Sharable<?>>();
        worlds.forEach(world -> layout(policy, target, world, profile.getProfileType()).owners().forEach((share, owner) -> {
            if (owner.equals(profile)) {
                shares.add(share);
            }
        }));
        return shares;
    }

    private static InventoryStatus status(boolean live, boolean stored) {
        return live ? (stored ? InventoryStatus.MIXED_INVENTORY : InventoryStatus.LIVE_INVENTORY)
                : (stored ? InventoryStatus.STORED_INVENTORY : InventoryStatus.NO_DATA_FOUND);
    }

    private CompletableFuture<Layout> selectLayout(List<Layout> layouts, ProfileReads reads,
                                                    Map<Sharable<?>, Object> live, int index) {
        var candidate = layouts.get(index);
        if (layouts.size() == 1) {
            return CompletableFuture.completedFuture(candidate);
        }
        var modeSpecific = InventorySlots.SHARES.stream().filter(share -> {
            var key = candidate.owners().get(share);
            return key != null && layouts.stream().noneMatch(other -> other != candidate
                    && key.equals(other.owners().get(share)));
        }).toList();
        return reads.load(candidate, modeSpecific).thenCompose(profiles -> {
            for (var share : modeSpecific) {
                var key = candidate.owners().get(share);
                if (key.equals(reads.live.get(share)) ? live.get(share) != null
                        : profiles.get(key).map(profile -> profile.get(share) != null).orElse(false)) {
                    return CompletableFuture.completedFuture(candidate);
                }
            }
            return index + 1 < layouts.size() ? selectLayout(layouts, reads, live, index + 1)
                    : selectStatsLayout(layouts, reads, 0);
        });
    }

    private CompletableFuture<Layout> selectStatsLayout(List<Layout> layouts, ProfileReads reads, int index) {
        var candidate = layouts.get(index);
        return reads.load(candidate, DISPLAY).thenCompose(profiles -> {
            if (profiles.values().stream().anyMatch(Optional::isPresent)) {
                return CompletableFuture.completedFuture(candidate);
            }
            if (index == layouts.size() - 1) {
                return CompletableFuture.completedFuture(layouts.getFirst());
            }
            return selectStatsLayout(layouts, reads, index + 1);
        });
    }

    private final class ProfileReads {
        private final Map<ProfileKey, CompletableFuture<Optional<PlayerProfile>>> pending = new HashMap<>();
        private final Map<Sharable<?>, ProfileKey> live;

        private ProfileReads(Map<Sharable<?>, ProfileKey> live) {
            this.live = live;
        }

        CompletableFuture<Map<ProfileKey, Optional<PlayerProfile>>> load(Layout layout, List<Sharable<?>> shares) {
            var batch = new LinkedHashMap<ProfileKey, CompletableFuture<Optional<PlayerProfile>>>();
            for (var share : shares) {
                var key = layout.owners().get(share);
                if (key != null && !key.equals(live.get(share))) {
                    batch.put(key, pending.computeIfAbsent(key, source::findPlayerProfile));
                }
            }
            return CompletableFuture.allOf(batch.values().toArray(CompletableFuture[]::new)).thenApply(ignored -> {
                var profiles = new HashMap<ProfileKey, Optional<PlayerProfile>>();
                batch.forEach((key, future) -> profiles.put(key, future.resultNow()));
                return profiles;
            });
        }
    }

    private static Layout layout(ProfileOwnership.Policy policy, OfflinePlayer target, String world, ProfileType type) {
        var owners = new HashMap<Sharable<?>, ProfileKey>();
        // Sharing applies routes in order. The last read supplies an overlapping share.
        for (var route : policy.profiles(target, world, type, false)) {
            route.getShares().forEach(share -> owners.put(share, route.getProfileKey()));
        }
        return new Layout(type, Map.copyOf(owners));
    }

    private Map<Sharable<?>, ProfileKey> liveRoutes(Player player) {
        var active = checkpoints.activeOwner(player);
        var policy = ownership.policy();
        var routes = new HashMap<>(layout(policy, player, active.world(), policy.settings().type(active.mode())).owners());
        checkpoints.savedInventoryOwners(player).ifPresent(saved -> {
            for (var share : InventorySlots.SHARES) {
                routes.remove(share);
                var key = saved.readOwner(share);
                if (key != null) {
                    routes.put(share, key);
                }
            }
        });
        return Map.copyOf(routes);
    }

    private record Layout(ProfileType type, Map<Sharable<?>, ProfileKey> owners) { }

    private static PlayerInventoryCheckpoints.Owner physicalOwner(Player player) {
        return player == null ? null : new PlayerInventoryCheckpoints.Owner(player.getWorld().getName(), player.getGameMode());
    }

    private static PlayerInventoryData data(Map<Sharable<?>, Object> values, InventoryStatus status,
                                            ProfileType type, boolean locationsEnabled) {
        var location = (Location) values.get(Sharables.LAST_LOCATION);
        String locationText = !locationsEnabled ? ChatColor.RED + "Disabled in Config"
                : location == null || !location.isWorldLoaded() ? "N/A (No Location Data)"
                : String.format("%s (%.1f, %.1f, %.1f)", location.getWorld().getName(),
                    location.getX(), location.getY(), location.getZ());
        return new PlayerInventoryData(
                InventorySlots.copy((ItemStack[]) values.get(Sharables.INVENTORY), 36),
                InventorySlots.copy((ItemStack[]) values.get(Sharables.ARMOR), 4),
                InventorySlots.copy((ItemStack) values.get(Sharables.OFF_HAND)),
                InventorySlots.copy((ItemStack[]) values.get(Sharables.ENDER_CHEST), PlayerStats.ENDER_CHEST_SIZE), status, type,
                (Double) values.get(Sharables.HEALTH), (Double) values.get(Sharables.MAX_HEALTH),
                (Integer) values.get(Sharables.LEVEL), (Float) values.get(Sharables.EXPERIENCE),
                (Integer) values.get(Sharables.FOOD_LEVEL), (Float) values.get(Sharables.SATURATION), locationText);
    }

    public boolean isCurrent(InventorySnapshot snapshot, OfflinePlayer target) {
        var current = Bukkit.getPlayer(snapshot.target());
        if (current != snapshot.session()) {
            return false;
        }
        var policy = ownership.policy();
        var live = current == null ? Map.<Sharable<?>, ProfileKey>of() : liveRoutes(current);
        if (current != null && (transitions.isTransitioning(current)
                || !current.isOnline() || !Objects.equals(snapshot.physical(), physicalOwner(current))
                || !Objects.equals(snapshot.active(), checkpoints.activeOwner(current)))) {
            return false;
        }
        // A selected group keeps its exact key. World selections follow the same routes as game play.
        boolean exactGroup = snapshot.selectedProfile() != null
                && snapshot.selectedProfile().getContainerType() == ContainerType.GROUP;
        return live.equals(snapshot.liveOwners()) && (exactGroup || snapshot.directLive()
                || layout(policy, target, snapshot.world(), snapshot.type()).owners().equals(snapshot.owners()));
    }

    public enum EditResult { UNCHANGED, APPLIED_LIVE, LIVE_SAVE_DEFERRED, SAVED, SAVED_FOR_LOGIN }

    public record GiveResult(int accepted, EditResult result) { }

    private record GiveTarget(ProfileKey owner, Player session, PlayerInventoryCheckpoints.Owner active,
                              PlayerInventoryCheckpoints.Owner physical, ProfileKey liveOwner) { }

    /** Adds items to the authoritative main inventory for the requested world and mode. */
    public CompletableFuture<GiveResult> give(OfflinePlayer player, String world, ProfileType type, ItemStack request,
                                              BooleanSupplier authorized) {
        if (request.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("The item to give is empty."));
        }
        var item = request.clone();
        return onServer(() -> {
            var target = giveTarget(player, world, type);
            boolean live = target.owner().equals(target.liveOwner());
            var contents = live
                    ? CompletableFuture.completedFuture(target.session().getInventory().getStorageContents())
                    : source.findPlayerProfile(target.owner()).thenApply(profile ->
                            profile.map(value -> value.get(Sharables.INVENTORY)).orElse(null));
            return contents.thenCompose(current -> onServer(() -> {
                if (!authorized.getAsBoolean()) {
                    throw new InventoryProfileChange.Refused("You no longer have permission to give inventory items.");
                }
                var currentTarget = giveTarget(player, world, type);
                if (target.session() != currentTarget.session() || !target.equals(currentTarget)) {
                    throw InventoryProfileChange.conflict();
                }
                var original = InventorySlots.copy(current, 36);
                var revised = InventorySlots.copy(original, original.length);
                int limit = live ? target.session().getInventory().getMaxStackSize() : 64;
                int accepted = fillStorage(revised, item, Math.min(limit, item.getMaxStackSize()));
                if (accepted == 0) {
                    return CompletableFuture.completedFuture(new GiveResult(0, EditResult.UNCHANGED));
                }
                var changes = List.of(new InventoryProfileChange(target.owner(), Sharables.INVENTORY, original, revised));
                var liveOwners = live ? Map.<Sharable<?>, ProfileKey>of(Sharables.INVENTORY, target.liveOwner())
                        : Map.<Sharable<?>, ProfileKey>of();
                return commitChanges(player.getUniqueId(), target.session(), target.active(), liveOwners, changes)
                        .thenApply(result -> new GiveResult(accepted, result));
            })).thenCompose(future -> future);
        }).thenCompose(future -> future);
    }

    private GiveTarget giveTarget(OfflinePlayer target, String world, ProfileType type) {
        var current = Bukkit.getPlayer(target.getUniqueId());
        if (current != null && (!current.isOnline() || !checkpoints.isActiveSession(current)
                || transitions.isTransitioning(current))) {
            throw InventoryProfileChange.conflict();
        }
        if (checkpoints.hasQuitCustody(target.getUniqueId()) || checkpoints.hasInventoryEdit(target.getUniqueId())) {
            throw InventoryProfileChange.conflict();
        }
        var owner = layout(ownership.policy(), target, knownWorld(world).orElse(world), type).owners().get(Sharables.INVENTORY);
        if (owner == null) {
            throw new InventoryProfileChange.Refused("The requested inventory has no configured owner.");
        }
        return new GiveTarget(owner, current, current == null ? null : checkpoints.activeOwner(current), physicalOwner(current),
                current == null ? null : liveRoutes(current).get(Sharables.INVENTORY));
    }

    private static int fillStorage(ItemStack[] slots, ItemStack item, int limit) {
        int remaining = item.getAmount();
        for (var stack : slots) {
            if (remaining == 0) break;
            if (stack != null && stack.isSimilar(item)) {
                int added = Math.min(remaining, Math.max(0, limit - stack.getAmount()));
                stack.setAmount(stack.getAmount() + added);
                remaining -= added;
            }
        }
        for (int slot = 0; slot < slots.length && remaining > 0; slot++) {
            if (slots[slot] == null) {
                int added = Math.min(remaining, limit);
                slots[slot] = item.clone();
                slots[slot].setAmount(added);
                remaining -= added;
            }
        }
        return item.getAmount() - remaining;
    }

    public CompletableFuture<EditResult> commit(Player editor, InventorySnapshot snapshot, InventorySlots original,
                                                InventorySlots revised) {
        return onServer(() -> {
            if (!InventoryCommands.canUse(editor, InventoryCommands.MODIFY_PERMISSION)) {
                throw new InventoryProfileChange.Refused("You no longer have permission to modify this inventory.");
            }
            var changed = original.changes(revised, snapshot.owners());
            if (changed.stream().anyMatch(change -> !InventoryCommands.canEditShare(editor, snapshot, change.share()))) {
                throw new InventoryProfileChange.Refused("Your own live inventory is read-only in the editor.");
            }
            return commit(snapshot, changed);
        }).thenCompose(future -> future);
    }

    private CompletableFuture<EditResult> commit(InventorySnapshot snapshot, InventorySlots original,
                                                 InventorySlots revised) {
        return commit(snapshot, original.changes(revised, snapshot.owners()));
    }

    private CompletableFuture<EditResult> commit(InventorySnapshot snapshot, List<InventoryProfileChange> changed) {
        if (changed.isEmpty()) {
            return CompletableFuture.completedFuture(EditResult.UNCHANGED);
        }
        var target = Bukkit.getOfflinePlayer(snapshot.target());
        if (!isCurrent(snapshot, target) || checkpoints.hasInventoryEdit(snapshot.target())
                || checkpoints.hasQuitCustody(snapshot.target())) {
            throw InventoryProfileChange.conflict();
        }
        return commitChanges(snapshot.target(), snapshot.session(), snapshot.active(), snapshot.liveOwners(), changed);
    }

    public void validateLiveRestore(InventorySnapshot snapshot) {
        var target = snapshot.session();
        if (!snapshot.directLive() || target == null || !Objects.equals(snapshot.active(), snapshot.physical())
                || !checkpoints.isActiveSession(target) || !isCurrent(snapshot, target)
                || checkpoints.hasInventoryEdit(snapshot.target()) || checkpoints.hasQuitCustody(snapshot.target())
                || target.isDead() || !target.getItemOnCursor().isEmpty()) {
            throw new InventoryProfileChange.Refused("The target inventory is busy or its active profile changed. Reopen the snapshot and retry.");
        }
    }

    /** Applies the replacement after history has durably saved the recovery snapshot. */
    public CompletableFuture<EditResult> restoreLive(InventorySnapshot snapshot, InventorySlots replacement, Runnable recheck) {
        return onServer(() -> {
            validateLiveRestore(snapshot);
            recheck.run();
            var changes = InventorySlots.of(snapshot.data()).changes(replacement, snapshot.liveOwners());
            return changes.isEmpty() ? EditResult.UNCHANGED : applyLiveChanges(snapshot.session(), changes, false);
        });
    }

    private CompletableFuture<EditResult> commitChanges(UUID target, Player online, PlayerInventoryCheckpoints.Owner active,
                                                        Map<Sharable<?>, ProfileKey> liveOwners,
                                                        List<InventoryProfileChange> changed) {
        if (online != null) {
            if (!checkpoints.isActiveSession(online)) {
                throw InventoryProfileChange.conflict();
            }
            var live = changed.stream().filter(change -> change.owner().equals(liveOwners.get(change.share())))
                    .toList();
            if (!live.isEmpty()) {
                if (live.size() != changed.size()) {
                    throw new InventoryProfileChange.Refused("Live and stored moves must be saved separately.");
                }
                if (online.isDead() || !online.getItemOnCursor().isEmpty()) {
                    throw InventoryProfileChange.conflict();
                }
                return CompletableFuture.completedFuture(applyLiveChanges(online, live, true));
            }
            var policy = ownership.policy();
            var writes = new HashSet<ProfileKey>();
            policy.profiles(online, active.world(), policy.settings().type(active.mode()), true)
                    .forEach(route -> writes.add(route.getProfileKey()));
            checkpoints.savedInventoryOwners(online).ifPresent(saved ->
                    saved.writes().values().forEach(writes::addAll));
            if (changed.stream().anyMatch(change -> writes.contains(change.owner()))) {
                throw InventoryProfileChange.conflict();
            }
        }
        var key = GlobalProfileKey.of(target, changed.getFirst().owner().getPlayerName());
        var write = source.modifyGlobalProfile(key, global -> {
            if (online == null) {
                global.addInventoryReloads(changed);
            }
        }, changed);
        checkpoints.trackInventoryEdit(target, write);
        return write.thenApply(ignored -> online == null ? EditResult.SAVED_FOR_LOGIN : EditResult.SAVED);
    }

    private EditResult applyLiveChanges(Player target, List<InventoryProfileChange> changes, boolean captureEditHistory) {
        var retained = changes.stream().map(change -> InventorySlots.read(target, change.share())).toList();
        var replacements = new ArrayList<>();
        for (int index = 0; index < changes.size(); index++) {
            replacements.add(changes.get(index).merge(retained.get(index)));
        }
        if (captureEditHistory) {
            history.capture(target, HistoryTrigger.ADMIN_EDIT);
        }
        int index = 0;
        try {
            for (; index < changes.size(); index++) {
                InventorySlots.write(target, changes.get(index).share(), replacements.get(index));
            }
        } catch (RuntimeException failure) {
            for (; index >= 0; index--) {
                try {
                    InventorySlots.write(target, changes.get(index).share(), retained.get(index));
                } catch (RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
        target.updateInventory();
        return checkpoints.saveInventoryEdit(target) ? EditResult.APPLIED_LIVE : EditResult.LIVE_SAVE_DEFERRED;
    }

    /** Compatibility entry point for a caller supplying a complete replacement. */
    @ApiStatus.AvailableSince("5.2")
    public CompletableFuture<Void> savePlayerInventoryData(@NotNull OfflinePlayer target, @NotNull String world,
            @NotNull ProfileType type, @NotNull ItemStack[] contents, @NotNull ItemStack[] armor, @Nullable ItemStack offHand) {
        var replacement = new InventorySlots(contents, armor, offHand);
        return load(target, world, type).thenCompose(snapshot -> onServer(() ->
                commit(snapshot, InventorySlots.of(snapshot.data()), replacement))).thenCompose(future -> future)
                .thenApply(ignored -> null);
    }

    private <T> CompletableFuture<T> onServer(Supplier<T> action) {
        var result = new CompletableFuture<T>();
        Runnable task = () -> {
            try {
                result.complete(action.get());
            } catch (RuntimeException error) {
                result.completeExceptionally(error);
            }
        };
        try {
            if (Bukkit.isPrimaryThread()) {
                task.run();
            } else {
                Bukkit.getScheduler().runTask(plugin, task);
            }
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
        }
        return result;
    }
}
