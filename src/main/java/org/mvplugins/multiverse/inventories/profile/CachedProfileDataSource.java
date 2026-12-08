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
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

@Service
final class CachedProfileDataSource implements ProfileDataSource {

    private final ProfileStorage storage;
    private final ProfileCacheManager cache;
    private final PlayerNamesMapper names;

    @Inject
    CachedProfileDataSource(ProfileStorage storage, ProfileCacheManager cache, PlayerNamesMapper names) {
        this.storage = storage;
        this.cache = cache;
        this.names = names;
    }

    // Submission and logical cache invalidation share a lock. I/O stays in the storage provider.
    @Override
    public synchronized CompletableFuture<PlayerProfile> getPlayerProfile(ProfileKey key) {
        ProfileKey target = resolve(key.scope()).forProfileType(key.getProfileType());
        return cache.getOrLoadPlayerProfile(target, () -> storage.readProfile(target)
                .thenApply(result -> result.orElseGet(() -> PlayerProfile.newProfile(target))));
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
    public synchronized CompletableFuture<Void> updatePlayerProfile(PlayerProfile profile) {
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
        var saved = storage.writeProfile(snapshot);
        if (cached == null || !cached.isDone() || cached.isCompletedExceptionally() || cached.getNow(null) != profile) {
            cache.clearCacheForProfile(key);
        }
        return saved.whenComplete((ignored, failure) -> {
            if (failure != null) {
                cache.clearCacheForProfile(key, cached);
            }
        }).thenCompose(ignored -> remember(target.scope()));
    }

    synchronized CompletableFuture<Void> saveOutgoingProfiles(List<PlayerProfile> snapshots) {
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

    @Override
    public CompletableFuture<Void> deletePlayerProfile(ProfileKey key) {
        return deletePlayerProfiles(key.scope(), new ProfileType[]{key.getProfileType()});
    }

    @Override
    public synchronized CompletableFuture<Void> deletePlayerProfiles(ProfileScope scope, ProfileType[] types) {
        List<ProfileType> selection = List.of(types);
        if (selection.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        if (ProfileTypes.isAll(types)) {
            return deletePlayerProfiles(scope);
        }
        var deleted = storage.deleteProfiles(resolve(scope), selection);
        cache.clearScope(scope, key -> selection.contains(key.getProfileType()));
        return deleted;
    }

    @Override
    public synchronized CompletableFuture<Void> deletePlayerProfiles(ProfileScope scope) {
        var deleted = storage.deleteScope(resolve(scope));
        cache.clearScope(scope, key -> true);
        return deleted;
    }

    @Override
    public synchronized CompletableFuture<Void> clonePlayerProfiles(ProfileScope from, ProfileScope to, ProfileType[] types) {
        List<ProfileType> selection = List.of(types);
        if (selection.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        if (ProfileTypes.isAll(types)) {
            return clonePlayerProfiles(from, to);
        }
        var source = resolve(from);
        var target = resolveForWrite(to);
        var cloned = storage.cloneProfiles(source, target, selection);
        cache.clearScope(to, key -> selection.contains(key.getProfileType()));
        return cloned.thenCompose(ignored -> remember(target));
    }

    @Override
    public synchronized CompletableFuture<Void> clonePlayerProfiles(ProfileScope from, ProfileScope to) {
        var source = resolve(from);
        var target = resolveForWrite(to);
        var cloned = storage.cloneScope(source, target);
        cache.clearScope(to, key -> true);
        return cloned.thenCompose(ignored -> remember(target));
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
    public synchronized CompletableFuture<GlobalProfile> getGlobalProfile(GlobalProfileKey key) {
        return cache.getOrLoadGlobalProfile(key.getPlayerUUID(), () -> storage.readGlobalProfile(key)
                .thenApply(result -> result.orElseGet(() -> new GlobalProfile(key.getPlayerUUID(), key.getPlayerName(), "", false))));
    }

    @Override
    public CompletableFuture<Option<GlobalProfile>> getExistingGlobalProfile(GlobalProfileKey key) {
        return storage.readGlobalProfile(key).thenApply(Option::ofOptional);
    }

    @Override
    public synchronized CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> consumer) {
        var previousName = new AtomicReference<String>();
        var modified = storage.modifyGlobalProfile(key, profile -> {
            previousName.set(profile.getLastKnownName());
            consumer.accept(profile);
        });
        cache.clearGlobal(key.getPlayerUUID());
        return modified.thenCompose(snapshot -> names.saveChangedName(snapshot.uuid(), previousName.get(), snapshot.lastKnownName()));
    }

    @Override
    public synchronized CompletableFuture<Void> updateGlobalProfile(GlobalProfile profile) {
        var snapshot = profile.snapshot();
        names.observeName(snapshot.uuid(), snapshot.lastKnownName());
        var saved = storage.writeGlobalProfile(snapshot);
        cache.clearGlobal(snapshot.uuid());
        return saved.thenCompose(ignored -> names.saveObservedNames());
    }

    @Override
    public synchronized CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key, boolean clearPlayerProfiles) {
        var owner = resolve(key);
        var deleted = storage.deleteGlobalProfile(owner);
        cache.clearGlobal(owner.getPlayerUUID());
        if (!clearPlayerProfiles) {
            return deleted;
        }
        return deleted.thenCompose(ignored -> CompletableFuture.allOf(Arrays.stream(ContainerType.values())
                .map(type -> storage.listContainers(type).thenCompose(names -> CompletableFuture.allOf(names.stream()
                        .map(name -> ProfileScope.of(type, name, owner))
                        .map(this::deletePlayerProfiles)
                        .toArray(CompletableFuture[]::new))))
                .toArray(CompletableFuture[]::new)));
    }

    @Override
    public List<String> listContainerDataNames(ContainerType type) {
        return storage.listContainers(type).join();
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
                : names.remember(player.getPlayerUUID(), name);
    }

    private GlobalProfileKey resolve(GlobalProfileKey key) {
        return names.getKey(key.getPlayerUUID()).getOrElse(() -> {
            String name = key.getPlayerName();
            return name == null || name.isBlank() ? GlobalProfileKey.of(key.getPlayerUUID(), key.getPlayerUUID().toString()) : key;
        });
    }
}
