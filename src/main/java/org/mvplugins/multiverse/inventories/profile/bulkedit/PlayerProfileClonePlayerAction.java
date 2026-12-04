package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;

import java.util.concurrent.CompletableFuture;

final class PlayerProfileClonePlayerAction extends AllSharesPlayerScopeAction {

    private final GlobalProfileKey fromPlayer;

    PlayerProfileClonePlayerAction(MultiverseInventories inventories,
                                   PlayerProfilesPayload bulkProfilesPayload,
                                   GlobalProfileKey fromPlayer) {
        super(inventories, bulkProfilesPayload);
        this.fromPlayer = fromPlayer;
    }

    @Override
    protected CompletableFuture<Void> performAction(ProfileScope key) {
        ProfileScope fromKey = new ProfileScope(key.container(), fromPlayer);
        return profileDataSource.clonePlayerProfiles(fromKey, key, bulkProfilesPayload.profileTypes())
                .thenCompose(ignore -> profileDataSource.modifyGlobalProfile(
                        key.player(),
                        profile -> profile.setLoadOnLogin(true)
                ));
    }
}
