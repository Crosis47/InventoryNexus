package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

final class GlobalProfileClearAction extends BulkEditAction<GlobalProfileKey> {

    private final boolean clearPlayerProfile;

    GlobalProfileClearAction(MultiverseInventories inventories, GlobalProfileKey[] globalProfileKeys, boolean clearPlayerProfiles) {
        super(inventories, globalProfileKeys);
        this.clearPlayerProfile = clearPlayerProfiles;
    }

    @Override
    protected GlobalProfileKey playerKey(GlobalProfileKey key) {
        return key;
    }

    @Override
    protected List<GlobalProfileKey> aggregateKeys() {
        return Arrays.stream(globalProfileKeys).distinct().toList();
    }

    @Override
    protected CompletableFuture<Void> performAction(GlobalProfileKey key) {
        return profileDataSource.deleteGlobalProfile(key, clearPlayerProfile);
    }

    @Override
    protected boolean canAffectLiveState() {
        return clearPlayerProfile;
    }

    @Override
    protected boolean affects(GlobalProfileKey key, ProfileKey owner, Sharable<?> share) {
        return key.equals(owner.scope().player());
    }
}
