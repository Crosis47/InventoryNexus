package org.mvplugins.multiverse.inventories.profile;

import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;

import java.util.List;
import java.util.Map;
import java.util.UUID;

record DatabaseState(Map<Key, String> profiles, Map<UUID, GlobalProfile.Snapshot> globals, Map<UUID, String> names) {

    record Key(UUID player, ContainerType scopeType, String scopeName, String type) {
        static Key of(ProfileScope scope, String type) {
            return new Key(scope.player().getPlayerUUID(), scope.container().getContainerType(), scope.container().getDataName(), type);
        }

        ProfileScope scope() {
            return ProfileScope.of(scopeType, scopeName, GlobalProfileKey.of(player, null));
        }

        boolean matches(ProfileScope scope) {
            return player.equals(scope.player().getPlayerUUID()) && scopeType == scope.container().getContainerType()
                    && scopeName.equals(scope.container().getDataName());
        }
    }

    record ProfileEdit(Key key, String payload) {
    }

    record GlobalEdit(UUID player, GlobalProfile.Snapshot snapshot) {
    }

    /** A null value removes a row. A null name map leaves the name index intact. */
    record Edit(List<ProfileEdit> profiles, List<GlobalEdit> globals, Map<UUID, String> names,
                Map<UUID, String> nameChanges) {
        Edit(List<ProfileEdit> profiles, List<GlobalEdit> globals, Map<UUID, String> names) {
            this(profiles, globals, names, null);
        }
        static Edit profiles(List<ProfileEdit> profiles) {
            return new Edit(List.copyOf(profiles), List.of(), null);
        }

        static Edit global(UUID player, GlobalProfile.Snapshot snapshot) {
            return new Edit(List.of(), List.of(new GlobalEdit(player, snapshot)), null);
        }

        static Edit names(Map<UUID, String> names) {
            return new Edit(List.of(), List.of(), Map.copyOf(names));
        }

        static Edit nameChanges(Map<UUID, String> names) {
            return new Edit(List.of(), List.of(), null, Map.copyOf(names));
        }
    }
}
