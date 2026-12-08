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

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
    private final Map<UUID, Checkpoint> online = new HashMap<>();
    private final Map<UUID, CompletableFuture<Void>> quitWrites = new ConcurrentHashMap<>();
    private final PriorityQueue<Checkpoint> scheduled = new PriorityQueue<>(Comparator.comparingLong(checkpoint -> checkpoint.due));
    private long tick;

    @Inject
    PlayerInventoryCheckpoints(MultiverseInventories plugin, InventoriesConfig config) {
        this.plugin = plugin;
        this.config = config;
        worldKey = new NamespacedKey(plugin, "inventory-world");
        modeKey = new NamespacedKey(plugin, "inventory-game-mode");
    }

    public void start() {
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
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
        var data = player.getPersistentDataContainer();
        data.set(worldKey, PersistentDataType.STRING, world);
        data.set(modeKey, PersistentDataType.STRING, mode.name());
        retainOwner(player, new Owner(world, mode));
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

    public void trackQuit(UUID player, CompletableFuture<Void> write) {
        quitWrites.put(player, write);
        write.whenComplete((ignored, failure) -> quitWrites.remove(player, write));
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
