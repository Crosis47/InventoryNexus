package org.mvplugins.multiverse.inventories.profile;

import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;

import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

@Service
public final class ProfileCacheManager {

    private final ProfileStorage storage;
    private final AsyncCache<ProfileKey, PlayerProfile> profiles;
    private final AsyncCache<UUID, GlobalProfile> globals;

    @Inject
    ProfileCacheManager(InventoriesConfig config, ProfileStorage storage) {
        this.storage = storage;
        profiles = Caffeine.newBuilder()
                .expireAfterAccess(config.getPlayerProfileCacheExpiry(), TimeUnit.MINUTES)
                .maximumSize(config.getPlayerProfileCacheSize())
                .recordStats()
                .buildAsync();
        globals = Caffeine.newBuilder()
                .expireAfterAccess(config.getGlobalProfileCacheExpiry(), TimeUnit.MINUTES)
                .maximumSize(config.getGlobalProfileCacheSize())
                .recordStats()
                .buildAsync();
    }

    CompletableFuture<PlayerProfile> getOrLoadPlayerProfile(ProfileKey key, Supplier<CompletableFuture<PlayerProfile>> loader) {
        return profiles.get(key, (ignored, executor) -> loader.get());
    }

    CompletableFuture<GlobalProfile> getOrLoadGlobalProfile(UUID id, Supplier<CompletableFuture<GlobalProfile>> loader) {
        return globals.get(id, (ignored, executor) -> loader.get());
    }

    CompletableFuture<PlayerProfile> getCachedProfile(ProfileKey key) {
        return profiles.getIfPresent(key);
    }

    void clearCacheForProfile(ProfileKey key) {
        profiles.asMap().remove(key);
    }

    void clearCacheForProfile(ProfileKey key, CompletableFuture<PlayerProfile> expected) {
        if (expected != null) {
            profiles.asMap().remove(key, expected);
        }
    }

    void clearScope(ProfileScope scope, Predicate<ProfileKey> selection) {
        profiles.asMap().keySet().removeIf(key -> key.scope().equals(scope) && selection.test(key));
    }

    void clearGlobal(UUID id) {
        globals.asMap().remove(id);
    }

    public void clearPlayerCache(String playerName) {
        clearPlayerProfileCache(key -> playerName.equals(key.getPlayerName()));
    }

    public void clearPlayerCache(UUID playerUUID) {
        clearPlayerProfileCache(key -> playerUUID.equals(key.getPlayerUUID()));
        clearGlobal(playerUUID);
    }

    public void clearPlayerProfileCache(Predicate<ProfileKey> predicate) {
        storage.clearReadCache();
        profiles.asMap().keySet().removeIf(predicate);
    }

    public void clearAllPlayerProfileCaches() {
        storage.clearReadCache();
        profiles.asMap().clear();
    }

    public void clearGlobalProfileCache(Predicate<UUID> predicate) {
        globals.asMap().keySet().removeIf(predicate);
    }

    public void clearAllGlobalProfileCaches() {
        globals.asMap().clear();
    }

    public void clearAllCache() {
        clearAllPlayerProfileCaches();
        clearAllGlobalProfileCaches();
    }

    public Map<String, CacheStats> getCacheStats() {
        Map<String, CacheStats> stats = new HashMap<>(storage.getCacheStats());
        stats.put("globalProfileCache", globals.synchronous().stats());
        stats.put("profileCache", profiles.synchronous().stats());
        return stats;
    }
}
