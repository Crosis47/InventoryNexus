package org.mvplugins.multiverse.inventories.profile;

import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** The warmed MariaDB state and its durable, bounded write queue. */
final class MariaDbLiveStorage implements ProfileStorage, AutoCloseable {

    private final MariaDbProfileStorage database;
    private final DatabaseJournal journal;
    private final int capacity;
    private final Logger logger;
    private final AtomicInteger pending = new AtomicInteger();
    private final Map<DatabaseState.Key, String> profiles;
    private final Map<UUID, GlobalProfile.Snapshot> globals;
    private final Map<UUID, String> names = new HashMap<>();
    private final Map<String, UUID> normalizedNames = new HashMap<>();
    private CompletableFuture<Void> writes = CompletableFuture.completedFuture(null);
    private volatile Throwable flushFailure;
    private volatile boolean closed;
    private boolean closing;

    MariaDbLiveStorage(MariaDbProfileStorage database, DatabaseJournal journal, int capacity, Logger logger) throws IOException {
        this.database = database;
        this.journal = journal;
        this.capacity = capacity;
        this.logger = logger;
        for (var entry : journal.entries()) {
            database.apply(DatabaseJournal.read(entry)).join();
            DatabaseJournal.committed(entry);
        }
        var state = database.readState().join();
        profiles = new HashMap<>(state.profiles());
        globals = new HashMap<>(state.globals());
        state.names().forEach(this::indexName);
    }

    void checkHealthy() {
        if (flushFailure != null || pending.get() >= capacity) {
            throw new IllegalStateException("InventoryNexus cannot commit MariaDB profiles. Pending writes are saved for restart.", flushFailure);
        }
    }

    void checkLogin(UUID player) {
        checkHealthy();
        database.checkOnline(player).join();
    }

    String status() {
        return "MariaDB | pending writes " + pending.get() + (flushFailure == null ? "" : " | restart required for recovery");
    }

    /** Capture the publication tail under the same lock as journal admission. */
    synchronized <T> CompletableFuture<T> publish(Supplier<CompletableFuture<T>> submit) {
        if (closing || flushFailure != null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "MariaDB cannot publish this bulk edit. Pending journal entries are retained for recovery.", flushFailure));
        }
        var accepted = submit.get();
        var publication = writes;
        return accepted.thenCompose(value -> publication.thenApply(ignored -> value));
    }

    @Override
    public synchronized CompletableFuture<Optional<PlayerProfile>> readProfile(ProfileKey key) {
        return complete(() -> Optional.ofNullable(profiles.get(key(key))).map(PlayerProfileJsonSerializer::decodeRecord)
                .filter(values -> !values.isEmpty())
                .map(values -> PlayerProfileJsonSerializer.deserialize(key, values)));
    }

    @Override
    public synchronized CompletableFuture<Void> writeProfile(PlayerProfile snapshot) {
        return writeProfiles(List.of(snapshot));
    }

    @Override
    public synchronized CompletableFuture<Void> writeProfiles(List<PlayerProfile> snapshots) {
        return complete(() -> {
            checkHealthy();
            var edits = snapshots.stream().map(snapshot -> {
                var key = key(ProfileKey.fromPlayerProfile(snapshot));
                var payload = profiles.get(key);
                var values = PlayerProfileJsonSerializer.serialize(snapshot,
                        payload == null ? Map.of() : PlayerProfileJsonSerializer.decodeRecord(payload));
                return new DatabaseState.ProfileEdit(key,
                        values.isEmpty() ? null : PlayerProfileJsonSerializer.encodeRecord(values));
            }).toList();
            replaceProfiles(edits);
            return null;
        });
    }

    @Override
    public synchronized CompletableFuture<List<String>> listProfileTypes(ProfileScope scope) {
        return CompletableFuture.completedFuture(profiles.keySet().stream().filter(key -> key.matches(scope))
                .map(DatabaseState.Key::type).sorted().toList());
    }

    synchronized CompletableFuture<Map<ProfileScope, List<String>>> listStoredProfiles(GlobalProfileKey player) {
        var stored = new HashMap<ProfileScope, List<String>>();
        // This map already includes locally accepted edits waiting for database publication.
        for (var key : profiles.keySet()) {
            if (key.player().equals(player.getPlayerUUID())) {
                var scope = ProfileScope.of(key.scopeType(), key.scopeName(), player);
                stored.computeIfAbsent(scope, ignored -> new ArrayList<>()).add(key.type());
            }
        }
        stored.replaceAll((scope, types) -> types.stream().sorted().toList());
        return CompletableFuture.completedFuture(Map.copyOf(stored));
    }

    @Override
    public synchronized CompletableFuture<Void> deleteProfiles(ProfileScope scope, List<ProfileType> types) {
        return complete(() -> {
            replaceProfiles(types.stream().map(type -> new DatabaseState.ProfileEdit(DatabaseState.Key.of(scope, type.getName()), null)).toList());
            return null;
        });
    }

    @Override
    public synchronized CompletableFuture<Void> deleteScope(ProfileScope scope) {
        return complete(() -> {
            replaceProfiles(scopeDeletes(scope));
            return null;
        });
    }

    @Override
    public synchronized CompletableFuture<Void> cloneProfiles(ProfileScope from, ProfileScope to, List<ProfileType> types) {
        return complete(() -> {
            if (!from.equals(to)) {
                replaceProfiles(types.stream().map(type -> cloneProfile(from, to, type.getName())).toList());
            }
            return null;
        });
    }

    @Override
    public synchronized CompletableFuture<Void> cloneScope(ProfileScope from, ProfileScope to) {
        return complete(() -> {
            if (!from.equals(to)) {
                var incoming = profiles.keySet().stream().filter(key -> key.matches(from))
                        .map(key -> cloneProfile(from, to, key.type())).toList();
                if (!incoming.isEmpty()) {
                    var edits = new ArrayList<>(scopeDeletes(to));
                    edits.addAll(incoming);
                    replaceProfiles(edits);
                }
            }
            return null;
        });
    }

    private DatabaseState.ProfileEdit cloneProfile(ProfileScope from, ProfileScope to, String type) {
        var payload = profiles.get(DatabaseState.Key.of(from, type));
        if (payload != null) {
            PlayerProfileJsonSerializer.decodeRecord(payload);
        }
        return new DatabaseState.ProfileEdit(DatabaseState.Key.of(to, type), payload);
    }

    private List<DatabaseState.ProfileEdit> scopeDeletes(ProfileScope scope) {
        return profiles.keySet().stream().filter(key -> key.matches(scope))
                .map(key -> new DatabaseState.ProfileEdit(key, null)).toList();
    }

    private void replaceProfiles(List<DatabaseState.ProfileEdit> edits) {
        if (!edits.isEmpty()) {
            commit(DatabaseState.Edit.profiles(edits));
            for (var edit : edits) {
                if (edit.payload() == null) {
                    profiles.remove(edit.key());
                } else {
                    profiles.put(edit.key(), edit.payload());
                }
            }
        }
    }

    @Override
    public CompletableFuture<Void> migratePlayerName(String oldName, String newName) {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public synchronized CompletableFuture<Optional<GlobalProfile>> readGlobalProfile(GlobalProfileKey key) {
        return CompletableFuture.completedFuture(Optional.ofNullable(globals.get(key.getPlayerUUID())).map(MariaDbLiveStorage::profile));
    }

    @Override
    public synchronized CompletableFuture<Void> writeGlobalProfile(GlobalProfile.Snapshot snapshot) {
        return complete(() -> {
            replaceGlobal(snapshot);
            return null;
        });
    }

    @Override
    public synchronized CompletableFuture<GlobalProfile.Snapshot> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change) {
        return complete(() -> {
            var previous = globals.get(key.getPlayerUUID());
            var profile = previous == null ? new GlobalProfile(key.getPlayerUUID(), key.getPlayerName(), "", false) : profile(previous);
            change.accept(profile);
            var snapshot = profile.snapshot();
            replaceGlobal(snapshot);
            return snapshot;
        });
    }

    @Override
    public synchronized CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change,
                                                                     List<InventoryProfileChange> inventoryChanges) {
        return complete(() -> {
            checkHealthy();
            var rows = InventoryProfileChange.byOwner(inventoryChanges).entrySet().stream().map(entry -> {
                var owner = entry.getKey();
                var payload = profiles.get(key(owner));
                return InventoryProfileChange.edit(owner, entry.getValue(),
                        payload == null ? Map.of() : PlayerProfileJsonSerializer.decodeRecord(payload));
            }).toList();
            UUID player = key.getPlayerUUID();
            var previous = globals.get(player);
            var global = previous == null ? new GlobalProfile(player, key.getPlayerName(), "", false) : previous.toProfile();
            var before = global.snapshot();
            change.accept(global);
            var after = global.snapshot();
            var globalEdits = before.equals(after) ? List.<DatabaseState.GlobalEdit>of()
                    : List.of(new DatabaseState.GlobalEdit(player, after));
            commit(new DatabaseState.Edit(rows, globalEdits, null));
            rows.forEach(row -> profiles.put(row.key(), row.payload()));
            if (!globalEdits.isEmpty()) {
                globals.put(player, after);
            }
            return null;
        });
    }

    private void replaceGlobal(GlobalProfile.Snapshot snapshot) {
        UUID player = snapshot.uuid();
        if (!snapshot.equals(globals.get(player))) {
            commit(DatabaseState.Edit.global(player, snapshot));
            globals.put(player, snapshot);
        }
    }

    @Override
    public synchronized CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key) {
        return complete(() -> {
            UUID player = key.getPlayerUUID();
            if (!globals.containsKey(player)) {
                throw new IllegalStateException("No global profile exists for " + player);
            }
            commit(DatabaseState.Edit.global(player, null));
            globals.remove(player);
            return null;
        });
    }

    @Override
    public synchronized CompletableFuture<List<String>> listContainers(ContainerType type) {
        return CompletableFuture.completedFuture(profiles.keySet().stream().filter(key -> key.scopeType() == type)
                .map(DatabaseState.Key::scopeName).distinct().sorted().toList());
    }

    @Override
    public synchronized CompletableFuture<List<String>> listPlayerNames(ContainerType type, String name) {
        return CompletableFuture.completedFuture(profiles.keySet().stream()
                .filter(key -> key.scopeType() == type && key.scopeName().equals(name))
                .map(key -> names.getOrDefault(key.player(), key.player().toString())).distinct().sorted().toList());
    }

    @Override
    public synchronized CompletableFuture<List<UUID>> listGlobalPlayerIds() {
        return CompletableFuture.completedFuture(globals.keySet().stream().sorted().toList());
    }

    @Override
    public synchronized CompletableFuture<Map<UUID, String>> readPlayerNames() {
        return CompletableFuture.completedFuture(Map.copyOf(names));
    }

    @Override
    public synchronized CompletableFuture<Void> writePlayerNames(Map<UUID, String> names) {
        return complete(() -> {
            if (names.values().stream().map(name -> name.toLowerCase(Locale.ROOT)).distinct().count() != names.size()) {
                throw new IllegalArgumentException("Duplicate player names in the MariaDB name index");
            }
            if (!this.names.equals(names)) {
                var edit = DatabaseState.Edit.names(names);
                commit(edit);
                this.names.clear();
                normalizedNames.clear();
                edit.names().forEach(this::indexName);
            }
            return null;
        });
    }

    synchronized CompletableFuture<Void> changePlayerNames(Map<UUID, String> requested) {
        return complete(() -> {
            var changed = new HashMap<UUID, String>();
            var claimed = new java.util.HashSet<String>();
            for (var entry : requested.entrySet()) {
                var uuid = entry.getKey();
                var name = entry.getValue();
                var normalized = name.toLowerCase(Locale.ROOT);
                var existing = normalizedNames.get(normalized);
                if (!claimed.add(normalized) || (existing != null && !requested.containsKey(existing))) {
                    throw new IllegalArgumentException("Duplicate player names in the MariaDB name index");
                }
                if (!name.equals(names.get(uuid))) {
                    changed.put(uuid, name);
                }
            }
            if (!changed.isEmpty()) {
                commit(DatabaseState.Edit.nameChanges(changed));
                for (var uuid : changed.keySet()) {
                    var previous = names.get(uuid);
                    if (previous != null) {
                        normalizedNames.remove(previous.toLowerCase(Locale.ROOT), uuid);
                    }
                }
                changed.forEach(this::indexName);
            }
            return null;
        });
    }

    private void indexName(UUID uuid, String name) {
        names.put(uuid, name);
        normalizedNames.put(name.toLowerCase(Locale.ROOT), uuid);
    }

    private void commit(DatabaseState.Edit edit) {
        if (closing) {
            throw new RejectedExecutionException("InventoryNexus MariaDB journal is closing");
        }
        if (pending.get() >= capacity) {
            throw new IllegalStateException("InventoryNexus has reached the MariaDB journal capacity");
        }
        try {
            var entry = journal.append(edit);
            pending.incrementAndGet();
            writes = writes.thenCompose(ignored -> {
                var flushed = new CompletableFuture<Void>();
                publishWithRetry(edit, entry, 100, flushed);
                return flushed;
            }).whenComplete((ignored, error) -> {
                if (error != null && flushFailure == null) {
                    flushFailure = error;
                    logger.severe("InventoryNexus MariaDB writes paused. The journal will be replayed on startup. " + error.getMessage());
                }
            });
        } catch (IOException error) {
            throw new UncheckedIOException("Could not checkpoint the MariaDB player data", error);
        }
    }

    private void publishWithRetry(DatabaseState.Edit edit, java.nio.file.Path entry, long delayMillis,
                                  CompletableFuture<Void> flushed) {
        if (closed) {
            flushed.completeExceptionally(new IllegalStateException("Database has closed with pending journal entries"));
            return;
        }
        database.apply(edit).thenRun(() -> DatabaseJournal.committed(entry)).whenComplete((ignored, failure) -> {
            if (failure == null) {
                pending.decrementAndGet();
                flushed.complete(null);
                return;
            }
            Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
            boolean retryable = cause instanceof MariaDbProfileStorage.SqlOperationFailure sql && sql.retryable
                    || cause instanceof RejectedExecutionException || cause instanceof UncheckedIOException;
            if (!retryable || closed) {
                flushed.completeExceptionally(failure);
                return;
            }
            if (delayMillis == 100) {
                logger.warning("MariaDB profile publication will retry. Recovery is saved in the journal. " + cause.getMessage());
            }
            CompletableFuture.delayedExecutor(delayMillis, TimeUnit.MILLISECONDS)
                    .execute(() -> publishWithRetry(edit, entry, Math.min(5000, delayMillis * 2), flushed));
        });
    }

    @Override
    public void close() {
        CompletableFuture<Void> publication;
        synchronized (this) {
            closing = true;
            publication = writes;
        }
        try {
            publication.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
            logger.warning("InventoryNexus retained pending MariaDB writes for startup replay.");
        } finally {
            closed = true;
            database.close();
        }
    }

    private static DatabaseState.Key key(ProfileKey key) {
        return DatabaseState.Key.of(key.scope(), key.getProfileType().getName());
    }

    private static GlobalProfile profile(GlobalProfile.Snapshot snapshot) {
        return snapshot.toProfile();
    }

    private static <T> CompletableFuture<T> complete(Supplier<T> work) {
        try {
            return CompletableFuture.completedFuture(work.get());
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }
}
