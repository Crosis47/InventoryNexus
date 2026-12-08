package org.mvplugins.multiverse.inventories.handleshare;

import org.bukkit.entity.Player;
import org.jetbrains.annotations.ApiStatus;
import org.jvnet.hk2.annotations.Service;
import jakarta.inject.Inject;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps track of players who are currently having their sharable handling processed.
 * <br />
 * This is used to prevent infinite loops when updating sharables that may trigger events themselves or
 * when suppressing notifications during the handling process.
 *
 * @since 5.3
 */
@ApiStatus.AvailableSince("5.3")
@Service
public final class PlayerShareHandlingState {

    private final Map<UUID, AffectedProfiles> playerAffectedProfiles;
    private final Map<UUID, Integer> transitions = new ConcurrentHashMap<>();

    @Inject
    PlayerShareHandlingState() {
         this.playerAffectedProfiles = new ConcurrentHashMap<>();
    }

    void setPlayerAffectedProfiles(Player player, AffectedProfiles status) {
        this.playerAffectedProfiles.put(player.getUniqueId(), status);
    }

    void removePlayerAffectedProfiles(Player player) {
        this.playerAffectedProfiles.remove(player.getUniqueId());
    }

    void beginTransition(Player player) {
        transitions.merge(player.getUniqueId(), 1, Integer::sum);
    }

    void endTransition(Player player) {
        transitions.computeIfPresent(player.getUniqueId(), (id, count) -> count == 1 ? null : count - 1);
    }

    public boolean isTransitioning(Player player) {
        return transitions.containsKey(player.getUniqueId());
    }

    /**
     * Checks if the given player is currently having the given sharable handled.
     *
     * @param player    The player to check.
     * @param sharable  The sharable to check.
     * @return True if the player is having the sharable handled, false otherwise.
     *
     * @since 5.3
     */
    @ApiStatus.AvailableSince("5.3")
    public boolean isHandlingSharable(Player player, Sharable<?> sharable) {
        AffectedProfiles status = this.playerAffectedProfiles.get(player.getUniqueId());
        return status != null && status.isShareToRead(sharable);
    }
}
