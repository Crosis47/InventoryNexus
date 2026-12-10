package org.mvplugins.multiverse.inventories.profile;

import org.jvnet.hk2.annotations.Contract;
import io.vavr.control.Option;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileFileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A source for updating and retrieving player profiles via persistence.
 */
@Contract
public interface ProfileDataSource {

    /** Returns a view whose edits wait for durable storage publication. */
    default ProfileDataSource forBulkEdit() {
        return this;
    }

    /**
     * Gets the working profile. An empty working profile is created when there is no persisted record.
     *
     * @param profileKey The key of the profile to retrieve.
     * @return The player profile data.
     */
    CompletableFuture<PlayerProfile> getPlayerProfile(ProfileKey profileKey);

    /**
     * Reads the stored profile without creating a working profile. An empty result means the record
     * is absent. Read or decoding failures complete the future exceptionally.
     */
    CompletableFuture<Optional<PlayerProfile>> findPlayerProfile(ProfileKey profileKey);

    /**
     * Enumerates stored profile type identifiers in this scope, including types unknown to the current server.
     */
    CompletableFuture<List<String>> listStoredProfileTypes(ProfileScope scope);

    /** Enumerates a player's stored scopes and raw type identifiers without loading profile contents. */
    default CompletableFuture<Map<ProfileScope, List<String>>> listStoredProfiles(GlobalProfileKey player) {
        var profiles = new HashMap<ProfileScope, List<String>>();
        var scan = CompletableFuture.<Void>completedFuture(null);
        // Keep file reads sequential so large numbers of worlds do not fill the storage queue.
        for (var type : List.of(ContainerType.GROUP, ContainerType.WORLD)) {
            scan = scan.thenCompose(ignored -> listContainerDataNamesAsync(type)).thenCompose(names -> {
                var reads = CompletableFuture.<Void>completedFuture(null);
                for (var name : names) {
                    var scope = ProfileScope.of(type, name, player);
                    reads = reads.thenCompose(ignored -> listStoredProfileTypes(scope)).thenAccept(types -> {
                        if (!types.isEmpty()) {
                            profiles.put(scope, List.copyOf(types));
                        }
                    });
                }
                return reads;
            });
        }
        return scan.thenApply(ignored -> Map.copyOf(profiles));
    }

    /**
     * Saves the supplied profile state.
     *
     * @param playerProfile The profile for the player that is being updated.
     * @return Future that completes when the profile has been updated.
     */
    CompletableFuture<Void> updatePlayerProfile(PlayerProfile playerProfile);

    /**
     * Deletes the specified profile.
     * <br />
     * This action is irreversible.
     *
     * @param profileKey    The key of the profile to delete
     * @return Future that completes when the profile has been deleted.
     */
    CompletableFuture<Void> deletePlayerProfile(ProfileKey profileKey);

    /** Deletes the selected profile types in this scope. An empty selection is a no-op. */
    CompletableFuture<Void> deletePlayerProfiles(ProfileScope scope, ProfileType[] profileTypes);

    /** Deletes every stored profile type in this scope. */
    CompletableFuture<Void> deletePlayerProfiles(ProfileScope scope);

    /** Copies the selected profile types to the destination. A missing source type clears that destination type. */
    CompletableFuture<Void> clonePlayerProfiles(ProfileScope from, ProfileScope to, ProfileType[] profileTypes);

    /** Copies every stored profile type. A missing source scope leaves the destination untouched. */
    CompletableFuture<Void> clonePlayerProfiles(ProfileScope from, ProfileScope to);

    /** Compatibility entry point for callers using the historical scope key. */
    @Deprecated
    default CompletableFuture<Void> deletePlayerProfiles(ProfileFileKey key, ProfileType[] types) {
        return deletePlayerProfiles(key.scope(), types);
    }

    /** Compatibility entry point for callers using the historical scope key. */
    @Deprecated
    default CompletableFuture<Void> deletePlayerFile(ProfileFileKey key) {
        return deletePlayerProfiles(key.scope());
    }

    /** Compatibility entry point for callers using the historical scope key. */
    @Deprecated
    default CompletableFuture<Void> clonePlayerProfiles(ProfileFileKey from, ProfileFileKey to, ProfileType[] types) {
        return clonePlayerProfiles(from.scope(), to.scope(), types);
    }

    /** Compatibility entry point for callers using the historical scope key. */
    @Deprecated
    default CompletableFuture<Void> clonePlayerFile(ProfileFileKey from, ProfileFileKey to) {
        return clonePlayerProfiles(from.scope(), to.scope());
    }

    /**
     * Copies all the data belonging to oldName to newName and removes the old data.
     *
     * @param oldName the previous name of the player.
     * @param newName the new name of the player.
     * @throws IOException Thrown if something goes wrong while migrating the files.
     */
    void migratePlayerProfileName(String oldName, String newName) throws IOException;

    /**
     * Retrieves the global profile for a player which contains meta-data for the player.
     *
     * @param key The key of the player.
     * @return The global profile for the specified player asynchronously.
     */
    CompletableFuture<GlobalProfile> getGlobalProfile(GlobalProfileKey key);

    /**
     * Retrieves the global profile for a player which contains meta-data for the player if it exists.
     *
     * @param key The key of the player.
     * @return The stored global profile or {@link Option#none} if absent. Read failures complete the future exceptionally.
     */
    CompletableFuture<Option<GlobalProfile>> getExistingGlobalProfile(GlobalProfileKey key);

    /**
     * Modifies the global profile for a player and automatically saves it.
     *
     * @param key The key of the player.
     * @return A CompletableFuture that completes when the global profile has been saved.
     */
    CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> consumer);

    /** Applies a guarded inventory edit and its login metadata as one durable operation. */
    default CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> consumer,
                                                        List<InventoryProfileChange> inventoryChanges) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("Inventory edits are unavailable"));
    }

    /**
     * Persists a player's global profile metadata.
     *
     * @param globalProfile The global profile to persist.
     * @return A CompletableFuture that completes when the global profile has been updated.
     */
    CompletableFuture<Void> updateGlobalProfile(GlobalProfile globalProfile);

    /**
     * Deletes a player's global metadata and optionally their scoped profiles.
     *
     * @param key               The key of the player.
     * @param clearPlayerProfiles Whether to clear the player's scoped profiles.
     * @return A CompletableFuture that completes when the global profile has been deleted.
     */
    CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key, boolean clearPlayerFiles);

    /**
     * Lists the names of all available data containers of the specified type.
     *
     * @param containerType The type of the container (e.g., WORLD, GROUP) whose data names are to be listed.
     * @return A collection of strings representing the names of the data containers.
     */
    List<String> listContainerDataNames(ContainerType containerType);

    default CompletableFuture<List<String>> listContainerDataNamesAsync(ContainerType containerType) {
        return CompletableFuture.completedFuture(listContainerDataNames(containerType));
    }

    /**
     * Lists the names of all available player profiles within the given container type and container name.
     *
     * @param containerType The type of the container (e.g., WORLD, GROUP) whose player profiles are to be listed.
     * @param name The name of the container whose player profiles are to be listed.
     * @return A collection of strings representing the names of all available player profiles.
     */
    List<String> listPlayerProfileNames(ContainerType containerType, String containerName);

    /**
     * Retrieves a collection of UUIDs of all players who have a global profile.
     *
     * @return A collection of UUIDs of all players who have a global profile.
     */
    List<UUID> listGlobalProfileUUIDs();
}
