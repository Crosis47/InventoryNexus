package org.mvplugins.multiverse.inventories.handleshare;

import com.dumptruckman.minecraft.util.Logging;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.data.ProfileDataSnapshot;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.inventories.util.FutureNow;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class ShareHandlingUpdater {

    public static CompletableFuture<Void> updateProfile(final MultiverseInventories inventories,
                                                                 final Player player,
                                                                 final PersistingProfile profile) {
        return new ShareHandlingUpdater(inventories, player, profile).updateProfile();
    }

    public static void updatePlayer(final MultiverseInventories inventories,
                             final Player player,
                             final PersistingProfile profile) {
        new ShareHandlingUpdater(inventories, player, profile).updatePlayer();
    }

    private final Player player;
    private final PersistingProfile profile;
    private final ProfileDataSource profileDataSource;

    private ShareHandlingUpdater(MultiverseInventories inventories, Player player, PersistingProfile profile) {
        this.player = player;
        this.profile = profile;
        this.profileDataSource = inventories.getServiceLocator().getService(ProfileDataSource.class);
    }

    private CompletableFuture<Void> updateProfile() {
        if (profile.getShares().isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        var snapshot = new ProfileDataSnapshot();
        for (Sharable<?> sharable : profile.getShares()) {
            sharable.getHandler().updateProfile(snapshot, player);
        }
        return profileDataSource.getPlayerProfile(profile.getProfileKey())
                .thenCompose(playerProfile -> {
                    playerProfile.update(snapshot);
                    return profileDataSource.updatePlayerProfile(playerProfile);
                });
    }

    private void updatePlayer() {
        if (!profile.getShares().isEmpty()) {
            applyProfile(player, profile, FutureNow.get(profileDataSource.getPlayerProfile(profile.getProfileKey())));
        }
    }

    static void applyProfile(Player player, PersistingProfile profile, PlayerProfile playerProfile) {
        if (profile.getShares().isEmpty()) {
            return;
        }
        player.closeInventory();
        List<Sharable<?>> loaded = new ArrayList<>(profile.getShares().size());
        List<Sharable<?>> defaulted = new ArrayList<>(profile.getShares().size());
        for (Sharable<?> sharable : profile.getShares()) {
            if (sharable.getHandler().updatePlayer(player, playerProfile)) {
                loaded.add(sharable);
            } else {
                defaulted.add(sharable);
            }
        }
        if (!loaded.isEmpty()) {
            Logging.finer("Updated %s for %s", loaded, playerProfile);
        }
        if (!defaulted.isEmpty()) {
            Logging.finer("Defaulted %s for %s", defaulted, playerProfile);
        }
    }
}
