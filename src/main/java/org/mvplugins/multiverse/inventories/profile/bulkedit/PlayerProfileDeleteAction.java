package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.concurrent.CompletableFuture;

final class PlayerProfileDeleteAction extends PlayerProfileAction {


    private final Sharable sharable;

    public PlayerProfileDeleteAction(
            MultiverseInventories inventories,
            Sharable sharable,
            PlayerProfilesPayload bulkProfilesPayload
    ) {
        super(inventories, bulkProfilesPayload);
        this.sharable = sharable;
    }

    @Override
    protected CompletableFuture<Void> performAction(ProfileKey key) {
        return profileDataSource.getPlayerProfile(key)
                .thenCompose(playerProfile -> {
                    var edited = playerProfile.clone();
                    edited.set(sharable, null);
                    return profileDataSource.updatePlayerProfile(edited);
                })
                .thenCompose(ignore -> profileDataSource.modifyGlobalProfile(key, profile -> {
                    profile.setLoadOnLogin(true);
                }));
    }

    @Override
    protected boolean affects(ProfileKey key, ProfileKey owner, Sharable<?> share) {
        return sharable.equals(share) && key.equals(owner);
    }
}
