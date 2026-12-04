package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;

import java.util.List;
import java.util.Map;

abstract sealed class PlayerScopeAction extends BulkEditAction<ProfileScope>
        permits AllSharesPlayerScopeAction {

    private final PlayerProfilesAggregator profilesAggregator;
    protected final PlayerProfilesPayload bulkProfilesPayload;
    
    PlayerScopeAction(MultiverseInventories inventories, PlayerProfilesPayload bulkProfilesPayload) {
        super(inventories, bulkProfilesPayload.globalProfileKeys());
        this.profilesAggregator = inventories.getServiceLocator().getService(PlayerProfilesAggregator.class);
        this.bulkProfilesPayload = bulkProfilesPayload;
    }

    @Override
    protected GlobalProfileKey playerKey(ProfileScope scope) {
        return scope.player();
    }

    @Override
    protected List<ProfileScope> aggregateKeys() {
        return profilesAggregator.getProfileScopes(bulkProfilesPayload);
    }

    @Override
    public Map<String, List<String>> getActionSummary() {
        return bulkProfilesPayload.getSummary();
    }
}
