package org.mvplugins.multiverse.inventories.profile;

import io.vavr.control.Option;
import com.dumptruckman.minecraft.util.Logging;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Service
final class CachedProfileDataSource implements ProfileDataSource {

    private final ProfileStorage storage;
    private final ProfileCacheManager cache;
    private final PlayerNamesMapper names;
    private final boolean bulkEdit;
    private final Object submissionLock;

    @Inject
    CachedProfileDataSource(ProfileStorage storage, ProfileCacheManager cache, PlayerNamesMapper names) {
        this(storage, cache, names, false, new Object());
    }

    private CachedProfileDataSource(ProfileStorage storage, ProfileCacheManager cache, PlayerNamesMapper names,
                                    boolean bulkEdit, Object submissionLock) {
        this.submissionLock = submissionLock;
        this.storage = storage;
        this.cache = cache;
        this.names = names;
        this.bulkEdit = bulkEdit;
    }

    @Override
    public ProfileDataSource forBulkEdit() {
        return bulkEdit || !(storage instanceof MariaDbLiveStorage) ? this
                : new CachedProfileDataSource(storage, cache, names, true, submissionLock);
    }

    private <T> CompletableFuture<T> publish(Supplier<CompletableFuture<T>> write) {
        return bulkEdit && storage instanceof MariaDbLiveStorage mariaDb ? mariaDb.publish(write) : write.get();
    }

    // Submission and logical cache invalidation share a lock. I/O stays in the storage provider.
    @Override
    public CompletableFuture<PlayerProfile> getPlayerProfile(ProfileKey key) {
        synchronized (submissionLock) {
            ProfileKey target = resolve(key.scope()).forProfileType(key.getProfileType());
            return cache.getOrLoadPlayerProfile(target, () -> storage.readProfile(target)
                    .thenApply(result -> result.orElseGet(() -> PlayerProfile.newProfile(target))));
        }
    }

    @Override
    public CompletableFuture<Optional<PlayerProfile>> findPlayerProfile(ProfileKey key) {
        return storage.readProfile(resolve(key.scope()).forProfileType(key.getProfileType()));
    }

    @Override
    public CompletableFuture<List<String>> listStoredProfileTypes(ProfileScope scope) {
        return storage.listProfileTypes(resolve(scope));
    }

    @Override
    public CompletableFuture<Map<ProfileScope, List<String>>> listStoredProfiles(GlobalProfileKey player) {
        if (storage instanceof MariaDbLiveStorage mariaDb) {
            // MariaDB scopes are keyed by UUID. Keep the caller's name metadata on the returned scopes.
            return mariaDb.listStoredProfiles(player);
        }
        return ProfileDataSource.super.listStoredProfiles(player);
    }

    @Override
    public CompletableFuture<Void> updatePlayerProfile(PlayerProfile profile) {
        synchronized (submissionLock) {
            ProfileKey key = ProfileKey.fromPlayerProfile(profile);
            var cached = cache.getCachedProfile(key);
            PlayerProfile snapshot = profile.snapshotForStorage();
            var target = resolveForWrite(key.scope()).forProfileType(key.getProfileType());
            if (!Objects.equals(target.getPlayerName(), snapshot.getPlayerName())) {
                // A retained working profile can outlive an identity change.
                var renamed = PlayerProfile.newProfile(target);
                renamed.update(snapshot);
                snapshot = renamed;
            }
            var payload = snapshot;
            var saved = publish(() -> storage.writeProfile(payload));
            if (cached == null || !cached.isDone() || cached.isCompletedExceptionally() || cached.getNow(null) != profile) {
                cache.clearCacheForProfile(key);
            }
            return saved.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    cache.clearCacheForProfile(key, cached);
                }
            }).thenCompose(ignored -> remember(target.scope()));
        }
    }

    CompletableFuture<Void> saveOutgoingProfiles(List<PlayerProfile> snapshots) {
        synchronized (submissionLock) {
            if (snapshots.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            for (var snapshot : snapshots) {
                names.observeFirstName(snapshot.getPlayerUUID(), snapshot.getPlayerName());
            }
            var saved = storage.checkpointProfiles(snapshots);
            snapshots.forEach(profile -> cache.clearCacheForProfile(ProfileKey.fromPlayerProfile(profile)));
            saved.thenCompose(ignored -> names.saveObservedNames()).whenComplete((ignored, failure) -> {
                if (failure != null && !saved.isCompletedExceptionally()) {
                    Logging.warning("Could not save the profile name index: %s", failure.getMessage());
                }
            });
            return saved;
        }
    }

    @Override
    public CompletableFuture<Void> deletePlayerProfile(ProfileKey key) {
        return deletePlayerProfiles(key.scope(), new ProfileType[]{key.getProfileType()});
    }

    @Override
    public CompletableFuture<Void> deletePlayerProfiles(ProfileScope scope, ProfileType[] types) {
        synchronized (submissionLock) {
            List<ProfileType> selection = List.of(types);
            if (selection.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            if (ProfileTypes.isAll(types)) {
                return deletePlayerProfiles(scope);
            }
            var target = resolve(scope);
            var deleted = publish(() -> storage.deleteProfiles(target, selection));
            cache.clearScope(scope, key -> selection.contains(key.getProfileType()));
            return deleted;
        }
    }

    @Override
    public CompletableFuture<Void> deletePlayerProfiles(ProfileScope scope) {
        synchronized (submissionLock) {
            var target = resolve(scope);
            var deleted = publish(() -> storage.deleteScope(target));
            cache.clearScope(scope, key -> true);
            return deleted;
        }
    }

    @Override
    public CompletableFuture<Void> clonePlayerProfiles(ProfileScope from, ProfileScope to, ProfileType[] types) {
        synchronized (submissionLock) {
            List<ProfileType> selection = List.of(types);
            if (selection.isEmpty()) {
                return CompletableFuture.completedFuture(null);
            }
            if (ProfileTypes.isAll(types)) {
                return clonePlayerProfiles(from, to);
            }
            var source = resolve(from);
            var target = resolveForWrite(to);
            var cloned = publish(() -> storage.cloneProfiles(source, target, selection));
            cache.clearScope(to, key -> selection.contains(key.getProfileType()));
            return cloned.thenCompose(ignored -> remember(target));
        }
    }

    @Override
    public CompletableFuture<Void> clonePlayerProfiles(ProfileScope from, ProfileScope to) {
        synchronized (submissionLock) {
            var source = resolve(from);
            var target = resolveForWrite(to);
            var cloned = publish(() -> storage.cloneScope(source, target));
            cache.clearScope(to, key -> true);
            return cloned.thenCompose(ignored -> remember(target));
        }
    }

    @Override
    public void migratePlayerProfileName(String oldName, String newName) throws IOException {
        if (oldName == null || oldName.isBlank() || oldName.equals(newName)) {
            return;
        }
        try {
            storage.migratePlayerName(oldName, newName).join();
        } catch (CompletionException error) {
            if (error.getCause() instanceof UncheckedIOException io) {
                throw io.getCause();
            }
            throw new IOException("Could not migrate " + oldName + " to " + newName, error.getCause());
        } finally {
            cache.clearPlayerCache(oldName);
            cache.clearPlayerCache(newName);
        }
    }

    @Override
    public CompletableFuture<GlobalProfile> getGlobalProfile(GlobalProfileKey key) {
        synchronized (submissionLock) {
            return cache.getOrLoadGlobalProfile(key.getPlayerUUID(), () -> storage.readGlobalProfile(key)
                    .thenApply(result -> result.orElseGet(() -> new GlobalProfile(key.getPlayerUUID(), key.getPlayerName(), "", false))));
        }
    }

    @Override
    public CompletableFuture<Option<GlobalProfile>> getExistingGlobalProfile(GlobalProfileKey key) {
        return storage.readGlobalProfile(key).thenApply(Option::ofOptional);
    }

    @Override
    public CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> consumer) {
        synchronized (submissionLock) {
            var previousName = new AtomicReference<String>();
            var modified = publish(() -> storage.modifyGlobalProfile(key, profile -> {
                previousName.set(profile.getLastKnownName());
                consumer.accept(profile);
            }));
            cache.clearGlobal(key.getPlayerUUID());
            return modified.thenCompose(snapshot -> names.saveChangedName(snapshot.uuid(), previousName.get(),
                    snapshot.lastKnownName(), bulkEdit));
        }
    }

    @Override
    public CompletableFuture<Void> updateGlobalProfile(GlobalProfile profile) {
        synchronized (submissionLock) {
            var snapshot = profile.snapshot();
            names.observeName(snapshot.uuid(), snapshot.lastKnownName());
            var saved = storage.writeGlobalProfile(snapshot);
            cache.clearGlobal(snapshot.uuid());
            return saved.thenCompose(ignored -> names.saveObservedNames());
        }
    }

    @Override
    public synchronized CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change,
                                                                     List<InventoryProfileChange> inventoryChanges) {
        var player = resolve(key);
        var changes = inventoryChanges.stream().map(edit -> {
            if (!edit.owner().getPlayerUUID().equals(player.getPlayerUUID())) {
                throw new IllegalArgumentException("Inventory edit belongs to another player");
            }
            var owner = resolve(edit.owner().scope()).forProfileType(edit.owner().getProfileType());
            return edit.withOwner(owner);
        }).toList();
        var saved = storage.modifyGlobalProfile(player, change, changes);
        clearInventoryEditCache(player, changes);
        return saved.whenComplete((ignored, failure) -> clearInventoryEditCache(player, changes));
    }

    private void clearInventoryEditCache(GlobalProfileKey player, List<InventoryProfileChange> changes) {
        cache.clearGlobal(player.getPlayerUUID());
        changes.forEach(edit -> cache.clearCacheForProfile(edit.owner()));
    }

    @Override
    public CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key, boolean clearPlayerProfiles) {
        synchronized (submissionLock) {
            var owner = resolve(key);
            var deleted = publish(() -> storage.deleteGlobalProfile(owner));
            cache.clearGlobal(owner.getPlayerUUID());
            if (!clearPlayerProfiles) {
                return deleted;
            }
            for (var type : ContainerType.values()) {
                deleted = deleted.thenCompose(ignored -> storage.listContainers(type)).thenCompose(containers -> {
                    var clears = CompletableFuture.<Void>completedFuture(null);
                    for (var name : containers) {
                        clears = clears.thenCompose(ignored -> deletePlayerProfiles(ProfileScope.of(type, name, owner)));
                    }
                    return clears;
                });
            }
            return deleted;
        }
    }

    @Override
    public List<String> listContainerDataNames(ContainerType type) {
        return listContainerDataNamesAsync(type).join();
    }

    @Override
    public CompletableFuture<List<String>> listContainerDataNamesAsync(ContainerType type) {
        return storage.listContainers(type);
    }

    @Override
    public List<String> listPlayerProfileNames(ContainerType type, String name) {
        return storage.listPlayerNames(type, name).join();
    }

    @Override
    public List<UUID> listGlobalProfileUUIDs() {
        return storage.listGlobalPlayerIds().join();
    }

    private ProfileScope resolve(ProfileScope scope) {
        var owner = resolve(scope.player());
        names.checkAvailable(owner.getPlayerUUID(), owner.getPlayerName());
        return new ProfileScope(scope.container(), owner);
    }

    private ProfileScope resolveForWrite(ProfileScope scope) {
        var target = resolve(scope);
        var owner = target.player();
        names.observeFirstName(owner.getPlayerUUID(), owner.getPlayerName());
        return target;
    }

    private CompletableFuture<Void> remember(ProfileScope scope) {
        var player = scope.player();
        var name = player.getPlayerName();
        return name.equals(player.getPlayerUUID().toString()) ? CompletableFuture.completedFuture(null)
                : names.remember(player.getPlayerUUID(), name, bulkEdit);
    }

    private GlobalProfileKey resolve(GlobalProfileKey key) {
        return names.getKey(key.getPlayerUUID()).getOrElse(() -> {
            String name = key.getPlayerName();
            return name == null || name.isBlank() ? GlobalProfileKey.of(key.getPlayerUUID(), key.getPlayerUUID().toString()) : key;
        });
    }
}
