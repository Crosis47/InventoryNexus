package org.mvplugins.multiverse.inventories.profile;

import jakarta.inject.Inject;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.handleshare.PersistingProfile;
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership;
import org.mvplugins.multiverse.inventories.handleshare.SavedInventoryOwners;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.logging.Level;

/** Checkpoints active inventories through Minecraft's normal player-data save path. */
@Service
public final class PlayerInventoryCheckpoints {

    private static final int SAVES_PER_TICK = 2;
    private static final int RETRY_TICKS = 20;

    private final MultiverseInventories plugin;
    private final InventoriesConfig config;
    private final NamespacedKey worldKey;
    private final NamespacedKey modeKey;
    private final NamespacedKey routesKey;
    private final NamespacedKey uncertainHistorySharesKey;
    private final NamespacedKey seasonalGenerationKey;
    private final ProfileOwnership ownership;
    private final Map<UUID, Checkpoint> online = new HashMap<>();
    private final Map<UUID, CompletableFuture<Void>> quitWrites = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> inventoryEdits = new ConcurrentHashMap<>();
    private final Map<UUID, DepartingPlayer> quitCustody = new ConcurrentHashMap<>();
    private final PriorityQueue<Checkpoint> scheduled = new PriorityQueue<>(Comparator.comparingLong(checkpoint -> checkpoint.due));
    private long tick;

    @Inject
    PlayerInventoryCheckpoints(MultiverseInventories plugin, InventoriesConfig config, ProfileOwnership ownership) {
        this.plugin = plugin;
        this.config = config;
        this.ownership = ownership;
        worldKey = new NamespacedKey(plugin, "inventory-world");
        modeKey = new NamespacedKey(plugin, "inventory-game-mode");
        routesKey = new NamespacedKey(plugin, "inventory-owner-routes");
        uncertainHistorySharesKey = new NamespacedKey(plugin, "inventory-history-uncertain-shares");
        seasonalGenerationKey = new NamespacedKey(plugin, "inventory-seasonal-generation");
    }

    public void start() {
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    public boolean needsSeasonalReset(Player player, UUID generation) {
        return !generation.toString().equals(player.getPersistentDataContainer().get(seasonalGenerationKey, PersistentDataType.STRING));
    }

    public void markSeasonalResetApplied(Player player, UUID generation) {
        player.getPersistentDataContainer().set(seasonalGenerationKey, PersistentDataType.STRING, generation.toString());
    }

    /** Reads the profile identity persisted alongside the inventory loaded by Minecraft. */
    public Optional<Owner> savedOwner(Player player) {
        var data = player.getPersistentDataContainer();
        String world = data.get(worldKey, PersistentDataType.STRING);
        String mode = data.get(modeKey, PersistentDataType.STRING);
        if (world == null || world.isBlank() || mode == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Owner(world, GameMode.valueOf(mode)));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    /** Records ownership after applying a profile. The native save runs after the event completes. */
    public void profileApplied(Player player, String world, GameMode mode) {
        var routes = SavedInventoryOwners.capture(ownership.policy(), player, world, mode).encode();
        var data = player.getPersistentDataContainer();
        data.set(worldKey, PersistentDataType.STRING, world);
        data.set(modeKey, PersistentDataType.STRING, mode.name());
        data.set(routesKey, PersistentDataType.LIST.strings(), routes);
        retainOwner(player, new Owner(world, mode));
    }

    public Optional<SavedInventoryOwners> savedInventoryOwners(Player player) {
        return Optional.ofNullable(player.getPersistentDataContainer().get(routesKey, PersistentDataType.LIST.strings()))
                .map(routes -> SavedInventoryOwners.decode(routes, player));
    }

    public Set<String> uncertainHistoryShares(Player player) {
        var names = player.getPersistentDataContainer().get(uncertainHistorySharesKey, PersistentDataType.LIST.strings());
        return names == null ? Set.of() : Set.copyOf(names);
    }

    /** Keeps history from attributing shares that a completed handoff did not establish. */
    public void recordHistoryHandoff(Player player, Owner source, Owner destination, List<PersistingProfile> reads) {
        var policy = ownership.policy();
        var previous = savedOwner(player).filter(source::equals).flatMap(ignored -> savedInventoryOwners(player))
                .map(SavedInventoryOwners::reads)
                .orElseGet(() -> policy.owners(player, source.world(), source.mode(), false));
        var expected = policy.owners(player, destination.world(), destination.mode(), false);
        var loaded = new HashMap<Sharable<?>, ProfileKey>();
        reads.forEach(route -> route.getShares().forEach(share -> loaded.put(share, route.getProfileKey())));
        var alreadyUncertain = uncertainHistoryShares(player);
        var uncertain = SavedInventoryOwners.INVENTORY.stream().filter(share -> {
            var next = expected.getOrDefault(share, List.of()).stream().distinct().toList();
            if (loaded.containsKey(share)) {
                return !next.equals(List.of(loaded.get(share)));
            }
            return alreadyUncertain.contains(share.getNames()[0])
                    || !next.equals(previous.getOrDefault(share, List.of()).stream().distinct().toList());
        }).map(share -> share.getNames()[0]).toList();
        var data = player.getPersistentDataContainer();
        if (uncertain.isEmpty()) {
            data.remove(uncertainHistorySharesKey);
        } else {
            data.set(uncertainHistorySharesKey, PersistentDataType.LIST.strings(), uncertain);
        }
    }

    /** Tracks the live source after a veto without writing destination metadata. */
    public void retainOwner(Player player, Owner owner) {
        var checkpoint = online.computeIfAbsent(player.getUniqueId(), ignored -> new Checkpoint(player));
        scheduled.remove(checkpoint);
        checkpoint.owner = owner;
        checkpoint.force = true;
        if (interval() > 0) {
            schedule(checkpoint, 1);
        }
    }

    public Owner activeOwner(Player player) {
        var checkpoint = online.get(player.getUniqueId());
        return checkpoint == null ? savedOwner(player).orElseGet(() -> new Owner(
                player.getWorld().getName(), player.getGameMode())) : checkpoint.owner;
    }

    public boolean saveAppliedProfile(Player player) {
        var checkpoint = online.get(player.getUniqueId());
        return checkpoint != null && canSave(player) && saveIfChanged(checkpoint);
    }

    public void forget(Player player) {
        var checkpoint = online.remove(player.getUniqueId());
        if (checkpoint != null) {
            scheduled.remove(checkpoint);
        }
    }

    public CompletableFuture<Void> pendingQuit(UUID player) {
        return quitWrites.get(player);
    }

    public boolean hasQuitCustody(UUID player) {
        return quitCustody.containsKey(player);
    }

    public CompletableFuture<Void> pendingInventoryEdit(UUID player) {
        return inventoryEdits.get(player);
    }

    public boolean hasInventoryEdit(UUID player) {
        var pending = pendingInventoryEdit(player);
        return pending != null && !pending.isDone();
    }

    public void trackInventoryEdit(UUID player, CompletableFuture<Void> write) {
        inventoryEdits.put(player, write);
        write.whenComplete((ignored, failure) -> inventoryEdits.remove(player, write));
    }

    public boolean saveInventoryEdit(Player player) {
        var checkpoint = online.get(player.getUniqueId());
        if (checkpoint == null) {
            return false;
        }
        checkpoint.force = true;
        return saveAppliedProfile(player);
    }

    public boolean isActiveSession(Player player) {
        var checkpoint = online.get(player.getUniqueId());
        return checkpoint != null && checkpoint.player == player;
    }

    private void trackQuit(UUID player, CompletableFuture<Void> write) {
        quitWrites.put(player, write);
        write.whenComplete((ignored, failure) -> quitWrites.remove(player, write));
    }

    public void trackQuit(Player player, CompletableFuture<Void> write) {
        var departure = new DepartingPlayer(player, activeOwner(player));
        quitCustody.put(player.getUniqueId(), departure);
        trackQuit(player.getUniqueId(), write);
        write.thenRun(() -> quitCustody.remove(player.getUniqueId(), departure));
    }

    public void checkQuitCustody(BiConsumer<Player, Owner> check) {
        quitCustody.values().forEach(departure -> check.accept(departure.player(), departure.owner()));
    }

    public CompletableFuture<Void> drainQuitSaves() {
        return CompletableFuture.allOf(quitWrites.values().toArray(CompletableFuture[]::new));
    }

    public void beforeProfileSwitch(Player player) {
        var checkpoint = online.get(player.getUniqueId());
        if (interval() > 0 && checkpoint != null && canSave(player)) {
            saveIfChanged(checkpoint);
        }
    }

    public void reschedule() {
        scheduled.clear();
        long interval = interval();
        if (interval > 0) {
            for (var checkpoint : online.values()) {
                schedule(checkpoint, checkpoint.force ? 1 : interval);
            }
        }
    }

    private long interval() {
        return 20L * config.getInventoryCheckpointIntervalSeconds();
    }

    private void tick() {
        tick++;
        long interval = interval();
        if (interval == 0) {
            return;
        }
        for (int budget = SAVES_PER_TICK; budget > 0 && !scheduled.isEmpty() && scheduled.peek().due <= tick; budget--) {
            var checkpoint = scheduled.remove();
            checkpoint(checkpoint, interval);
        }
    }

    private void checkpoint(Checkpoint checkpoint, long interval) {
        Player player = checkpoint.player;
        if (!player.isOnline()) {
            online.remove(player.getUniqueId(), checkpoint);
            return;
        }
        if (!canSave(player)) {
            schedule(checkpoint, Math.min(RETRY_TICKS, interval));
            return;
        }
        saveIfChanged(checkpoint);
        schedule(checkpoint, interval);
    }

    private static boolean canSave(Player player) {
        return !player.isDead() && player.getItemOnCursor().isEmpty();
    }

    private boolean saveIfChanged(Checkpoint checkpoint) {
        Player player = checkpoint.player;
        try {
            ItemStack[] inventory = player.getInventory().getContents();
            ItemStack[] enderChest = player.getEnderChest().getContents();
            if (checkpoint.force || !Arrays.equals(checkpoint.inventory, inventory) || !Arrays.equals(checkpoint.enderChest, enderChest)) {
                player.saveData();
                checkpoint.inventory = copyItems(inventory);
                checkpoint.enderChest = copyItems(enderChest);
                checkpoint.force = false;
            }
            return true;
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not checkpoint the player data for " + player.getName(), failure);
            return false;
        }
    }

    private void schedule(Checkpoint checkpoint, long delay) {
        checkpoint.due = tick + delay;
        scheduled.add(checkpoint);
    }

    private static ItemStack[] copyItems(ItemStack[] inventory) {
        return Arrays.stream(inventory).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }

    public record Owner(String world, GameMode mode) {
    }

    private record DepartingPlayer(Player player, Owner owner) {
    }

    private static final class Checkpoint {
        private final Player player;
        private Owner owner;
        private ItemStack[] inventory;
        private ItemStack[] enderChest;
        private long due;
        private boolean force;

        private Checkpoint(Player player) {
            this.player = player;
        }
    }
}
