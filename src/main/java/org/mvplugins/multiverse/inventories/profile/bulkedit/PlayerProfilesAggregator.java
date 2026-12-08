package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.jvnet.hk2.annotations.Service;
import jakarta.inject.Inject;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroup;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

@Service
final class PlayerProfilesAggregator {

    private final WorldGroupManager worldGroupManager;

    @Inject
    PlayerProfilesAggregator(WorldGroupManager worldGroupManager) {
        this.worldGroupManager = worldGroupManager;
    }

    List<ProfileScope> getProfileScopes(PlayerProfilesPayload payload) {
        var containerKeys = payload.includeGroupsWorlds()
                ? includeGroupsWorlds(payload.containerKeys())
                : Arrays.stream(payload.containerKeys()).distinct().toList();
        return Arrays.stream(payload.globalProfileKeys()).distinct()
                .flatMap(player -> containerKeys.stream().map(container -> new ProfileScope(container, player)))
                .toList();
    }

    List<ProfileKey> getPlayerProfileKeys(PlayerProfilesPayload payload) {
        List<ProfileType> types = List.of(payload.profileTypes());
        return getProfileScopes(payload).stream()
                .flatMap(scope -> types.stream().map(scope::forProfileType))
                .toList();
    }

    private List<ContainerKey> includeGroupsWorlds(ContainerKey[] containerKeys) {
        var containerKeyList = new LinkedHashSet<>(Arrays.asList(containerKeys));
        for (ContainerKey containerKey : containerKeys) {
            if (containerKey.getContainerType() != ContainerType.GROUP) {
                continue;
            }
            WorldGroup group = worldGroupManager.getGroup(containerKey.getDataName());
            if (group == null) {
                continue;
            }
            containerKeyList.addAll(group.getApplicableWorlds().stream()
                    .map(worldName -> ContainerKey.create(ContainerType.WORLD, worldName))
                    .toList());
        }
        return List.copyOf(containerKeyList);
    }
}
