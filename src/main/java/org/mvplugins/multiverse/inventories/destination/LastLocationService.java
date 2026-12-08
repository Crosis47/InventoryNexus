package org.mvplugins.multiverse.inventories.destination;

import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.handleshare.SingleShareReader;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.util.FutureNow;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

@Service
public final class LastLocationService {

    private final MultiverseInventories plugin;
    private final WorldGroupManager groups;
    private final InventoriesConfig config;

    @Inject
    LastLocationService(MultiverseInventories plugin, WorldGroupManager groups, InventoriesConfig config) {
        this.plugin = plugin;
        this.groups = groups;
        this.config = config;
    }

    public Location resolve(Entity entity, World world, Location spawn) {
        if (!(entity instanceof Player player) || player.getWorld().equals(world)
                || !config.getActiveOptionalShares().contains(Sharables.LAST_LOCATION)) {
            return spawn;
        }
        var worldGroups = groups.getGroupsForWorld(world.getName());
        if (worldGroups.isEmpty() && !config.getUseOptionalsForUngroupedWorlds()) {
            return spawn;
        }
        for (var group : worldGroups) {
            if (group.getDisabledShares().contains(Sharables.LAST_LOCATION)) {
                return spawn;
            }
            if (group.isSharing(Sharables.LAST_LOCATION)) {
                if (group.containsWorld(player.getWorld().getName())) {
                    return spawn;
                }
                break;
            }
        }
        Location saved = FutureNow.get(SingleShareReader.of(plugin, player, world.getName(),
                ProfileTypes.forPlayer(player), Sharables.LAST_LOCATION).read());
        Location loaded = liveLocation(saved);
        return loaded == null ? spawn : loaded;
    }

    public CompletableFuture<Boolean> teleport(Player player, Location requested, boolean checkSafety) {
        return teleport(player, requested, checkSafety, () -> true);
    }

    public CompletableFuture<Boolean> teleport(Player player, Location requested, boolean checkSafety,
                                                BooleanSupplier stillCurrent) {
        if (!stillCurrent.getAsBoolean()) {
            return CompletableFuture.completedFuture(false);
        }
        Location destination = liveLocation(requested);
        if (destination == null || destination.equals(player.getLocation())) {
            return CompletableFuture.completedFuture(false);
        }
        Location origin = player.getLocation();
        World world = destination.getWorld();
        if (!world.getWorldBorder().isInside(destination)) {
            return CompletableFuture.completedFuture(false);
        }

        // Paper completes chunk loading on the server thread. A player who moved in the meantime keeps their new position.
        try {
            return world.getChunkAtAsync(destination).thenApply(chunk -> stillCurrent.getAsBoolean() && player.isOnline()
                    && player.getLocation().getWorld().equals(origin.getWorld())
                    && player.getLocation().distanceSquared(origin) < 1
                    && (!checkSafety || isSafe(destination))
                    && player.teleport(destination, TeleportCause.PLUGIN));
        } catch (NoSuchMethodError unsupportedServer) {
            return CompletableFuture.completedFuture(world.isChunkLoaded(destination.getBlockX() >> 4, destination.getBlockZ() >> 4)
                    && (!checkSafety || isSafe(destination)) && stillCurrent.getAsBoolean()
                    && player.teleport(destination, TeleportCause.PLUGIN));
        }
    }

    private boolean isSafe(Location location) {
        World world = location.getWorld();
        int y = location.getBlockY();
        return y > world.getMinHeight() && y + 1 < world.getMaxHeight()
                && world.getBlockAt(location).isPassable()
                && world.getBlockAt(location.getBlockX(), y + 1, location.getBlockZ()).isPassable()
                && world.getBlockAt(location.getBlockX(), y - 1, location.getBlockZ()).getType().isSolid();
    }

    private Location liveLocation(Location location) {
        if (location == null) {
            return null;
        }
        try {
            World world = location.getWorld();
            if (world == null || Bukkit.getWorld(world.getUID()) == null) {
                return null;
            }
            location.checkFinite();
            return new Location(world, location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch());
        } catch (IllegalArgumentException invalidOrUnloaded) {
            return null;
        }
    }
}
