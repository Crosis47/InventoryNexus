package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;

import java.util.concurrent.CompletableFuture;

final class PlayerProfileClearAction extends AllSharesPlayerScopeAction {

    public PlayerProfileClearAction(MultiverseInventories inventories, PlayerProfilesPayload bulkProfilesPayload) {
        super(inventories, bulkProfilesPayload);
    }

    @Override
    protected CompletableFuture<Void> performAction(ProfileScope key) {
        return profileDataSource.deletePlayerProfiles(key, bulkProfilesPayload.profileTypes())
                .thenCompose(ignore -> profileDataSource.modifyGlobalProfile(
                        key.player(),
                        profile -> profile.setLoadOnLogin(true)
                ));
    }
}
