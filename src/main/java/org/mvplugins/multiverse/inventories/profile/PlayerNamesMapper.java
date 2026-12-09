package org.mvplugins.multiverse.inventories.profile;

import com.dumptruckman.minecraft.util.Logging;
import io.vavr.control.Option;
import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@Service
public final class PlayerNamesMapper {

    private static PlayerNamesMapper instance;

    public static PlayerNamesMapper getInstance() {
        if (instance == null) {
            throw new IllegalStateException("Player names mapper has not been initialized yet.");
        }
        return instance;
    }

    private final ProfileStorage storage;
    private final Map<String, GlobalProfileKey> byName = new HashMap<>();
    private final Map<UUID, GlobalProfileKey> byId = new HashMap<>();
    private final Map<UUID, String> pendingNames = new HashMap<>();
    private CompletableFuture<Void> pendingSave = CompletableFuture.completedFuture(null);
    private boolean loaded;
    private boolean dirty;

    @Inject
    PlayerNamesMapper(ProfileStorage storage) {
        this.storage = storage;
        instance = this;
    }

    public void loadMap() {
        Logging.config("Loading player names map...");
        Map<UUID, String> saved = storage.readPlayerNames().join();
        if (saved.isEmpty()) {
            saved = rebuildIndex();
            storage.writePlayerNames(saved).join();
        }
        synchronized (this) {
            byName.clear();
            byId.clear();
            saved.forEach(this::recordName);
            pendingNames.clear();
            dirty = false;
            pendingSave = CompletableFuture.completedFuture(null);
            loaded = true;
        }
    }

    private Map<UUID, String> rebuildIndex() {
        Logging.info("Generating player names map from global profiles...");
        Map<UUID, String> names = new HashMap<>();
        for (UUID id : storage.listGlobalPlayerIds().join()) {
            storage.readGlobalProfile(GlobalProfileKey.of(id, "")).join()
                    .filter(profile -> !profile.getLastKnownName().isBlank())
                    .ifPresent(profile -> names.put(id, profile.getLastKnownName()));
        }
        return Map.copyOf(names);
    }

    synchronized CompletableFuture<Void> saveObservedNames() {
        return saveObservedNames(false);
    }

    private CompletableFuture<Void> saveObservedNames(boolean bulkEdit) {
        if (!loaded) {
            return CompletableFuture.failedFuture(new IllegalStateException("Player names mapper has not been loaded yet."));
        }
        if (storage instanceof MariaDbLiveStorage mariaDb && !pendingNames.isEmpty()) {
            var changes = Map.copyOf(pendingNames);
            java.util.function.Supplier<CompletableFuture<Void>> accept = () -> {
                var accepted = mariaDb.changePlayerNames(changes);
                // Publication failures after acceptance belong to the journal.
                if (!accepted.isCompletedExceptionally()) {
                    pendingNames.clear();
                }
                return accepted;
            };
            pendingSave = bulkEdit ? mariaDb.publish(accept) : accept.get();
            return pendingSave;
        }
        // A failed index write is retried on the next metadata update.
        if (dirty) {
            Map<UUID, String> snapshot = new HashMap<>();
            byId.forEach((id, key) -> snapshot.put(id, key.getPlayerName()));
            dirty = false;
            var saved = storage.writePlayerNames(Map.copyOf(snapshot));
            pendingSave = saved.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    synchronized (this) {
                        dirty = true;
                    }
                }
            });
        }
        return pendingSave;
    }

    synchronized CompletableFuture<Void> remember(UUID uuid, String name) {
        return remember(uuid, name, false);
    }

    synchronized CompletableFuture<Void> remember(UUID uuid, String name, boolean bulkEdit) {
        observeFirstName(uuid, name);
        return saveObservedNames(bulkEdit);
    }

    synchronized CompletableFuture<Void> saveChangedName(UUID uuid, String previousName, String name) {
        return saveChangedName(uuid, previousName, name, false);
    }

    synchronized CompletableFuture<Void> saveChangedName(UUID uuid, String previousName, String name, boolean bulkEdit) {
        var current = byId.get(uuid);
        if (current == null || current.getPlayerName().equals(previousName)) {
            observeName(uuid, name);
        }
        return saveObservedNames(bulkEdit);
    }

    synchronized void observeFirstName(UUID uuid, String name) {
        if (!byId.containsKey(uuid)) {
            observeName(uuid, name);
        }
    }

    private void recordName(UUID uuid, String name) {
        checkAvailable(uuid, name);
        GlobalProfileKey previous = byId.get(uuid);
        if (previous != null && previous.getPlayerName().equals(name)) {
            return;
        }
        var key = GlobalProfileKey.of(uuid, name);
        byId.put(uuid, key);
        if (previous != null) {
            byName.remove(normalize(previous.getPlayerName()), previous);
        }
        byName.put(normalize(name), key);
        if (storage instanceof MariaDbLiveStorage) {
            pendingNames.put(uuid, name);
        } else {
            dirty = true;
        }
    }

    synchronized void observeName(UUID uuid, String name) {
        if (name != null && !name.isBlank() && !name.equals(uuid.toString())) {
            recordName(uuid, name);
        }
    }

    public synchronized void checkAvailable(UUID uuid, String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        var existing = byName.get(normalize(name));
        if (existing != null && !existing.getPlayerUUID().equals(uuid)) {
            throw new IllegalStateException("The JSON profile name " + name + " is already associated with UUID " + existing.getPlayerUUID());
        }
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    public synchronized Option<GlobalProfileKey> getKey(String playerName) {
        return Option.of(playerName == null ? null : byName.get(normalize(playerName)));
    }

    public synchronized Option<GlobalProfileKey> getKey(UUID playerUUID) {
        return Option.of(byId.get(playerUUID));
    }

    public synchronized List<GlobalProfileKey> getKeys() {
        return List.copyOf(byName.values());
    }
}
