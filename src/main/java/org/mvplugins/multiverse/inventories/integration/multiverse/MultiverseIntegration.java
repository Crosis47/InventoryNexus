package org.mvplugins.multiverse.inventories.integration.multiverse;

import org.bukkit.entity.Player;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.helpers.EnforcementHandler;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.destination.LastLocationService;

import java.util.Objects;
import java.util.function.Consumer;

public final class MultiverseIntegration {

    private MultiverseIntegration() {
    }

    public static void register(MultiverseInventories plugin) {
        var core = MultiverseCoreApi.get();
        var destinations = core.getDestinationsProvider();
        if (destinations.getDestinationById("ll") != null) {
            throw new IllegalStateException("The Multiverse ll: destination is already registered");
        }
        destinations.registerDestination(new LastLocationDestination(core.getWorldManager(),
                plugin.getServiceLocator().getService(LastLocationService.class)));
    }

    public static Consumer<Player> worldGameModeEnforcer() {
        var core = MultiverseCoreApi.get();
        var enforcer = Objects.requireNonNull(core.getServiceLocator().getService(EnforcementHandler.class),
                "Multiverse world game-mode enforcement service is unavailable");
        return enforcer::handleGameModeEnforcement;
    }
}
