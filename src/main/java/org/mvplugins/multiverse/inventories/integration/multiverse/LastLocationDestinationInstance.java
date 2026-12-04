package org.mvplugins.multiverse.inventories.integration.multiverse;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.util.Vector;
import org.mvplugins.multiverse.core.destination.DestinationInstance;
import org.mvplugins.multiverse.core.world.WorldManager;
import org.mvplugins.multiverse.inventories.destination.LastLocationService;
import org.mvplugins.multiverse.external.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.external.vavr.control.Option;

public final class LastLocationDestinationInstance extends DestinationInstance<LastLocationDestinationInstance, LastLocationDestination> {

    private final WorldManager worldManager;
    private final LastLocationService locations;
    private final String worldName;

    LastLocationDestinationInstance(
            @NotNull LastLocationDestination destination,
            @NotNull WorldManager worldManager,
            @NotNull LastLocationService locations,
            @NotNull String worldName) {
        super(destination);
        this.worldManager = worldManager;
        this.locations = locations;
        this.worldName = worldName;
    }

    @Override
    public @NotNull Option<Location> getLocation(@NotNull Entity teleportee) {
        var world = worldManager.getLoadedWorld(worldName).getOrNull();
        if (world == null) {
            return Option.none();
        }
        return world.getBukkitWorld().map(loaded -> locations.resolve(teleportee, loaded, world.getSpawnLocation()));
    }

    @Override
    public @NotNull Option<Vector> getVelocity(@NotNull Entity teleportee) {
        return Option.none();
    }

    @Override
    public boolean checkTeleportSafety() {
        return true;
    }

    @Override
    public @NotNull Option<String> getFinerPermissionSuffix() {
        return Option.of(worldName);
    }

    @Override
    protected @NotNull String serialise() {
        return worldName;
    }
}
