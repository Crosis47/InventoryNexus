package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.share.Sharable;

import java.util.Set;

abstract sealed class AllSharesPlayerScopeAction extends PlayerScopeAction
        permits PlayerProfileClearAction, PlayerProfileCloneWorldGroupAction, PlayerProfileClonePlayerAction {

    private final Set<ProfileType> profileTypesSet;

    AllSharesPlayerScopeAction(MultiverseInventories inventories, PlayerProfilesPayload bulkProfilesPayload) {
        super(inventories, bulkProfilesPayload);
        this.profileTypesSet = Set.of(bulkProfilesPayload.profileTypes());
    }

    @Override
    protected boolean affects(ProfileScope key, ProfileKey owner, Sharable<?> share) {
        return key.equals(owner.scope()) && profileTypesSet.contains(owner.getProfileType());
    }
}
