package org.mvplugins.multiverse.inventories.integration.multiverse;

import org.bukkit.command.CommandSender;
import org.mvplugins.multiverse.core.destination.Destination;
import org.mvplugins.multiverse.core.destination.DestinationSuggestionPacket;
import org.mvplugins.multiverse.core.locale.MVCorei18n;
import org.mvplugins.multiverse.core.utils.result.Attempt;
import org.mvplugins.multiverse.core.utils.result.FailureReason;
import org.mvplugins.multiverse.core.world.WorldManager;
import org.mvplugins.multiverse.inventories.destination.LastLocationService;
import org.mvplugins.multiverse.external.acf.locales.MessageKey;
import org.mvplugins.multiverse.external.acf.locales.MessageKeyProvider;
import org.mvplugins.multiverse.external.jetbrains.annotations.NotNull;
import org.mvplugins.multiverse.external.jetbrains.annotations.Nullable;

import java.util.Collection;

public final class LastLocationDestination implements Destination<LastLocationDestination, LastLocationDestinationInstance, LastLocationDestination.InstanceFailureReason> {

    private final WorldManager worldManager;
    private final LastLocationService locations;

    LastLocationDestination(
            @NotNull WorldManager worldManager,
            @NotNull LastLocationService locations) {
        this.worldManager = worldManager;
        this.locations = locations;
    }

    @Override
    public @NotNull String getIdentifier() {
        return "ll";
    }

    @Override
    public @NotNull Attempt<LastLocationDestinationInstance, LastLocationDestination.InstanceFailureReason> getDestinationInstance(
            @NotNull CommandSender sender, @NotNull String destinationParams) {
        var target = worldManager.getLoadedWorldByNameOrAlias(destinationParams).getOrNull();
        if (target == null) {
            return Attempt.failure(InstanceFailureReason.WORLD_NOT_FOUND);
        }
        return Attempt.success(new LastLocationDestinationInstance(
                this,
                worldManager,
                locations,
                target.getName()));
    }

    @Override
    public @NotNull Collection<DestinationSuggestionPacket> suggestDestinations(@NotNull CommandSender commandSender, @Nullable String destinationParams) {
        return worldManager.getLoadedWorlds().stream()
                .map(world -> new DestinationSuggestionPacket(this, world.getName(), world.getName()))
                .toList();
    }

    public enum InstanceFailureReason implements FailureReason {
        WORLD_NOT_FOUND(MVCorei18n.DESTINATION_SHARED_FAILUREREASON_WORLDNOTFOUND),
        ;

        private final MessageKeyProvider messageKey;

        InstanceFailureReason(MessageKeyProvider message) {
            this.messageKey = message;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public MessageKey getMessageKey() {
            return messageKey.getMessageKey();
        }
    }
}
