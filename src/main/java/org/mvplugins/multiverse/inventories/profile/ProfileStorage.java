package org.mvplugins.multiverse.inventories.profile;

import org.jvnet.hk2.annotations.Contract;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Persistence boundary. Empty reads mean absence. Storage errors complete exceptionally. */
@Contract
interface ProfileStorage {

    CompletableFuture<Optional<PlayerProfile>> readProfile(ProfileKey key);

    CompletableFuture<Void> writeProfile(PlayerProfile snapshot);

    default CompletableFuture<Void> writeProfiles(List<PlayerProfile> snapshots) {
        return CompletableFuture.allOf(snapshots.stream().map(this::writeProfile).toArray(CompletableFuture[]::new));
    }

    /** Confirms custody of outgoing inventory. Publication may continue behind this acknowledgment. */
    default CompletableFuture<Void> checkpointProfiles(List<PlayerProfile> snapshots) {
        return writeProfiles(snapshots);
    }

    CompletableFuture<List<String>> listProfileTypes(ProfileScope scope);

    CompletableFuture<Void> deleteProfiles(ProfileScope scope, List<ProfileType> types);

    CompletableFuture<Void> deleteScope(ProfileScope scope);

    CompletableFuture<Void> cloneProfiles(ProfileScope from, ProfileScope to, List<ProfileType> types);

    CompletableFuture<Void> cloneScope(ProfileScope from, ProfileScope to);

    CompletableFuture<Void> migratePlayerName(String oldName, String newName);

    CompletableFuture<Optional<GlobalProfile>> readGlobalProfile(GlobalProfileKey key);

    CompletableFuture<Void> writeGlobalProfile(GlobalProfile.Snapshot snapshot);

    CompletableFuture<GlobalProfile.Snapshot> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change);

    default CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change,
                                                         List<InventoryProfileChange> inventoryChanges) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Inventory edits are unavailable"));
    }

    CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key);

    CompletableFuture<List<String>> listContainers(ContainerType type);

    CompletableFuture<List<String>> listPlayerNames(ContainerType type, String name);

    CompletableFuture<List<UUID>> listGlobalPlayerIds();

    CompletableFuture<Map<UUID, String>> readPlayerNames();

    CompletableFuture<Void> writePlayerNames(Map<UUID, String> names);

    default void clearReadCache() {
    }

    default Map<String, com.github.benmanes.caffeine.cache.stats.CacheStats> getCacheStats() {
        return Map.of();
    }
}
