package org.mvplugins.multiverse.inventories.history;

import jakarta.inject.Inject;
import net.minidev.json.JSONValue;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.handleshare.PlayerShareHandlingState;
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership;
import org.mvplugins.multiverse.inventories.handleshare.SavedInventoryOwners;
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

@Service
public final class InventoryHistory {

    private static final int PERIODIC_CHECKS_PER_TICK = 2;

    private final MultiverseInventories plugin;
    private final InventoriesConfig config;
    private final PlayerInventoryCheckpoints checkpoints;
    private final ProfileOwnership ownership;
    private final PlayerShareHandlingState sharing;
    private final Map<UUID, LastCapture> recent = new ConcurrentHashMap<>();
    private final Map<UUID, Due> players = new HashMap<>();
    private final PriorityQueue<Due> due = new PriorityQueue<>(Comparator.comparingLong(Due::tick));
    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicLong nextWarning = new AtomicLong();
    private HistoryStore store;
    private HistorySettings settings;
    private long clock;
    private long nextCleanup;
    private volatile boolean cleaning;
    private volatile boolean cleanupRemaining;

    @Inject
    InventoryHistory(MultiverseInventories plugin, InventoriesConfig config, PlayerInventoryCheckpoints checkpoints,
                     ProfileOwnership ownership, PlayerShareHandlingState sharing) {
        this.plugin = plugin;
        this.config = config;
        this.checkpoints = checkpoints;
        this.ownership = ownership;
        this.sharing = sharing;
    }

    public void start() {
        store = plugin.getStorageRuntime().history().orElse(null);
        if (store != null) {
            settings = HistorySettings.read(config.getConfig());
            plugin.getServer().getOnlinePlayers().forEach(this::joined);
            plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
            plugin.getLogger().info("MariaDB inventory history enabled with " + settings.retention().toHours() + " hours of retention.");
        }
    }

    public boolean enabled() {
        return store != null;
    }

    public void joined(Player player) {
        if (enabled() && interval() > 0 && !players.containsKey(player.getUniqueId())) {
            schedule(player, 1 + Math.floorMod(player.getUniqueId().hashCode(), interval()));
        }
    }

    public void left(Player player) {
        var scheduled = players.remove(player.getUniqueId());
        if (scheduled != null) {
            due.remove(scheduled);
        }
        recent.remove(player.getUniqueId());
    }

    public CompletableFuture<OptionalLong> capture(Player player, HistoryTrigger trigger) {
        return capture(player, trigger, () -> activeContext(player));
    }

    public CompletableFuture<OptionalLong> capture(Player player, String world, ProfileType type, String mode, HistoryTrigger trigger) {
        return capture(player, trigger, () -> {
            var outgoing = new CaptureContext(world, type, mode);
            // Outgoing captures may run after Bukkit has already moved the player.
            return isSpectator(mode) || ProfileTypes.SPECTATOR.equals(type) ? null : outgoing;
        });
    }

    private CompletableFuture<OptionalLong> capture(Player player, HistoryTrigger trigger,
                                                     Supplier<CaptureContext> context) {
        if (!enabled() || !settings.triggers().contains(trigger)) {
            return CompletableFuture.completedFuture(OptionalLong.empty());
        }
        try {
            if (!Bukkit.isPrimaryThread()) {
                throw new IllegalStateException("Live inventory history must be captured on the server thread");
            }
            var sampled = context.get();
            if (sampled == null) {
                return CompletableFuture.completedFuture(OptionalLong.empty());
            }
            var owners = owners(player, sampled);
            if (owners.isEmpty()) {
                return CompletableFuture.completedFuture(OptionalLong.empty());
            }
            return saveCapture(player, sampled.world(), sampled.mode(), ownershipLayout(owners),
                    HistoryInventory.capture(player, owners.keySet()), trigger);
        } catch (RuntimeException failure) {
            reportFailure("capture an inventory snapshot", failure);
            return CompletableFuture.failedFuture(failure);
        }
    }

    CompletableFuture<Long> saveBeforeRestore(Player player, Map<Sharable<?>, ProfileKey> live, HistoryInventory items) {
        Map<HistoryInventory.Section, List<List<String>>> owners = new TreeMap<>();
        for (var section : HistoryInventory.Section.values()) {
            var key = live.get(section.share());
            if (key != null && items.hasSection(section)) {
                owners.put(section, List.of(ownerIdentity(key)));
            }
        }
        return saveCapture(player, player.getWorld().getName(), player.getGameMode().name(), ownershipLayout(owners),
                items, HistoryTrigger.PRE_RESTORE)
                .thenApply(id -> id.orElseThrow(() -> new IllegalStateException("The pre-restore snapshot was not saved.")));
    }

    private CompletableFuture<OptionalLong> saveCapture(Player player, String world, String mode, String layout,
                                                         HistoryInventory items, HistoryTrigger trigger) {
        UUID uuid = player.getUniqueId();
        var capturedAt = Instant.now();
        var previous = recent.get(uuid);
        if (trigger != HistoryTrigger.PRE_RESTORE && previous != null && previous.owners().equals(layout)
                && !capturedAt.isBefore(previous.capturedAt()) && items.sameItems(previous.items())) {
            return previous.write().thenApply(ignored -> OptionalLong.empty());
        }
        var detached = items.detached();
        var write = store().record(new HistoryStore.Capture(uuid, player.getName(), world, mode, layout, capturedAt, trigger,
                HistoryInventory.FORMAT_VERSION, Bukkit.getUnsafe().getDataVersion(), items.occupiedSlots(), items.encode()));
        var last = new LastCapture(layout, detached, capturedAt, write);
        recent.put(uuid, last);
        return write.whenComplete((id, failure) -> {
            if (failure != null) {
                recent.remove(uuid, last);
                reportFailure("capture an inventory snapshot", failure);
            } else if (id.isPresent()) {
                recorded.incrementAndGet();
            }
        });
    }

    static boolean isSpectator(String mode) {
        return GameMode.SPECTATOR.name().equalsIgnoreCase(mode);
    }

    public HistoryStore store() {
        if (!enabled()) {
            throw new IllegalStateException("Inventory history is disabled");
        }
        return store;
    }

    public List<String> describe(HistoryStore.Snapshot snapshot) {
        return decode(snapshot).describe();
    }

    public List<String> compare(HistoryStore.Snapshot from, HistoryStore.Snapshot to) {
        requireMatchingProfiles(from.entry(), to.entry().player(), to.entry().owners());
        return decode(from).compareTo(decode(to));
    }

    public List<String> compareToCurrent(HistoryStore.Snapshot from, Player player) {
        return compareWithCurrent(from, player).changes();
    }

    public CurrentComparison compareWithCurrent(HistoryStore.Snapshot from, Player player) {
        var active = activeContext(player);
        if (active == null) {
            throw new IllegalArgumentException("Spectator inventories cannot be compared.");
        }
        var owners = owners(player, active);
        if (owners.isEmpty()) {
            throw new IllegalArgumentException("There is no attributable current inventory to compare.");
        }
        requireMatchingProfiles(from.entry(), player.getUniqueId(), ownershipLayout(owners));
        var changes = decode(from).compareTo(HistoryInventory.capture(player, owners.keySet()));
        return new CurrentComparison(active.world(), active.mode(), changes);
    }

    public record CurrentComparison(String world, String mode, List<String> changes) {
    }

    private static void requireMatchingProfiles(HistoryStore.Entry from, UUID player, String owners) {
        if (!from.player().equals(player) || !from.owners().equals(owners)) {
            throw new IllegalArgumentException("Choose two inventories with the same player and profile owners.");
        }
    }

    private static HistoryInventory decode(HistoryStore.Snapshot snapshot) {
        return HistoryInventory.decode(snapshot.formatVersion(), snapshot.payload());
    }

    private CaptureContext activeContext(Player player) {
        var active = checkpoints.activeOwner(player);
        if (player.getGameMode() == GameMode.SPECTATOR || active.mode() == GameMode.SPECTATOR) {
            return null;
        }
        return new CaptureContext(active.world(), ownership.policy().settings().type(active.mode()), active.mode().name());
    }

    Map<HistoryInventory.Section, List<List<String>>> currentOwners(Player player) {
        var context = activeContext(player);
        return context == null ? Map.of() : owners(player, context);
    }

    private Map<HistoryInventory.Section, List<List<String>>> owners(Player player, CaptureContext context) {
        var policy = ownership.policy();
        var saved = checkpoints.savedOwner(player).filter(owner -> owner.world().equals(context.world())
                && owner.mode().name().equalsIgnoreCase(context.mode())
                && policy.settings().type(owner.mode()).equals(context.type()));
        var profiles = saved.flatMap(ignored -> checkpoints.savedInventoryOwners(player))
                .map(SavedInventoryOwners::reads)
                .orElseGet(() -> policy.owners(player, context.world(), context.type(), false));
        Set<String> uncertain = saved.isPresent() ? checkpoints.uncertainHistoryShares(player) : Set.of();
        Map<HistoryInventory.Section, List<List<String>>> owners = new TreeMap<>();
        for (var section : HistoryInventory.Section.values()) {
            var share = section.share();
            var routes = profiles.getOrDefault(share, List.of()).stream().distinct().toList();
            if (!sharing.isHandlingSharable(player, share) && !uncertain.contains(share.getNames()[0]) && routes.size() == 1) {
                owners.put(section, List.of(ownerIdentity(routes.getFirst())));
            }
        }
        return owners;
    }

    static List<String> ownerIdentity(ProfileKey key) {
        return List.of(key.getContainerType().name(), key.getDataName(), key.getProfileType().getName());
    }

    private static String ownershipLayout(Map<HistoryInventory.Section, List<List<String>>> owners) {
        Map<String, Object> layout = new TreeMap<>();
        owners.forEach((section, scopes) -> layout.put(section.name(), scopes));
        return JSONValue.toJSONString(layout);
    }

    public String status() {
        if (!enabled()) {
            return "Inventory history is disabled. Requires MariaDB and history.enabled: true.";
        }
        return "Inventory history is enabled. " + settings.retention().toHours() + " hours of retention, " + store.pending()
                + " pending operations, " + recorded.get() + " snapshots saved and " + failures.get() + " failures since startup.";
    }

    private void tick() {
        clock++;
        if (!cleaning && (cleanupRemaining || clock >= nextCleanup)) {
            cleaning = true;
            cleanupRemaining = false;
            nextCleanup = clock + settings.cleanupInterval().toSeconds() * 20L;
            store.cleanBefore(Instant.now().minus(settings.retention())).whenComplete((more, failure) -> {
                if (failure != null) {
                    reportFailure("prune inventory history", failure);
                } else {
                    cleanupRemaining = more;
                }
                cleaning = false;
            });
        }
        for (int budget = PERIODIC_CHECKS_PER_TICK; budget > 0 && !due.isEmpty() && due.peek().tick() <= clock; budget--) {
            var next = due.remove();
            Player player = next.player();
            if (!player.isOnline()) {
                left(player);
                continue;
            }
            if (!player.isDead()) {
                capture(player, HistoryTrigger.PERIODIC);
            }
            schedule(player, interval());
        }
    }

    private long interval() {
        return settings.interval().toSeconds() * 20L;
    }

    private void schedule(Player player, long delay) {
        var next = new Due(player, clock + delay);
        players.put(player.getUniqueId(), next);
        due.add(next);
    }

    private void reportFailure(String action, Throwable failure) {
        failures.incrementAndGet();
        long now = System.currentTimeMillis();
        long next = nextWarning.get();
        if (now >= next && nextWarning.compareAndSet(next, now + 30_000)) {
            plugin.getLogger().warning("Could not " + action + ". " + failure.getMessage());
        }
    }

    private record LastCapture(String owners, HistoryInventory items, Instant capturedAt, CompletableFuture<OptionalLong> write) {
    }

    private record Due(Player player, long tick) {
    }

    private record CaptureContext(String world, ProfileType type, String mode) {
    }
}
