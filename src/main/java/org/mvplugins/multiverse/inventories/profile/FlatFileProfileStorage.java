package org.mvplugins.multiverse.inventories.profile;

import com.dumptruckman.bukkit.configuration.json.JsonConfiguration;
import com.dumptruckman.minecraft.util.Logging;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import jakarta.inject.Inject;
import net.minidev.json.JSONValue;
import net.minidev.json.parser.JSONParser;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.jvnet.hk2.annotations.Service;
import org.jvnet.hk2.annotations.ContractsProvided;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.mvplugins.multiverse.inventories.profile.PlayerProfileJsonSerializer.sectionMap;

@Service
@ContractsProvided(FlatFileProfileStorage.class)
final class FlatFileProfileStorage implements ProfileStorage {

    private static final int JOURNAL_CAPACITY = 256;
    private final AsyncFileIO io;
    private final ProfileFilesLocator files;
    private final Cache<File, FileConfiguration> documents;
    // Access under the I/O queue monitor, so a competing queued edit cannot leave a stale fast read.
    private final Map<File, Map<String, PlayerProfile>> accepted = new HashMap<>();
    private final Map<Path, Set<File>> publications = new HashMap<>();
    private final Map<File, CompletableFuture<Void>> ordinaryEdits = new HashMap<>();
    private DatabaseJournal journal;
    private Logger logger;

    @Inject
    FlatFileProfileStorage(AsyncFileIO io, ProfileFilesLocator files, InventoriesConfig config) {
        this.io = io;
        this.files = files;
        documents = Caffeine.newBuilder()
                .expireAfterAccess(config.getPlayerFileCacheExpiry(), TimeUnit.MINUTES)
                .maximumSize(config.getPlayerFileCacheSize())
                .recordStats()
                .build();
    }

    void openJournal(Path directory, Logger logger) {
        try {
            var local = new DatabaseJournal(directory);
            for (var entry : local.entries()) {
                publish(DatabaseJournal.read(entry));
                DatabaseJournal.committed(entry);
            }
            this.journal = local;
            this.logger = logger;
        } catch (IOException error) {
            throw new UncheckedIOException("Could not recover the JSON profile journal", error);
        }
    }

    void checkJournalCapacity() {
        synchronized (io) {
            if (publications.size() >= JOURNAL_CAPACITY) {
                throw new IllegalStateException("InventoryNexus has reached the JSON profile journal capacity");
            }
        }
    }

    int pendingPublications() {
        synchronized (io) {
            return publications.size();
        }
    }

    @Override
    public CompletableFuture<Optional<PlayerProfile>> readProfile(ProfileKey key) {
        File file = profileFile(key.scope());
        synchronized (io) {
            var buffered = accepted.get(file);
            if (buffered != null) {
                var snapshot = buffered.get(key.getProfileType().getName());
                if (snapshot != null) {
                    return CompletableFuture.completedFuture(Optional.of(snapshot.snapshotForStorage()));
                }
                // Other modes in this file are unaffected by the queued publications. The
                // published file can be read while the writer prepares its atomic replacement.
                if (!ordinaryEdits.containsKey(file)) {
                    return CompletableFuture.supplyAsync(() -> readStoredProfile(key, readDocument(file)), io.getExecutor());
                }
            }
            return io.queueFileCallable(file, () -> readStoredProfile(key, documents.get(file, FlatFileProfileStorage::readDocument)));
        }
    }

    private Optional<PlayerProfile> readStoredProfile(ProfileKey key, FileConfiguration document) {
        var section = document == null ? null : profileSection(document, key.getProfileType().getName());
        return section == null || section.getKeys(false).isEmpty() ? Optional.empty()
                : Optional.of(PlayerProfileJsonSerializer.deserialize(key, sectionMap(section)));
    }

    @Override
    public CompletableFuture<Void> checkpointProfiles(List<PlayerProfile> snapshots) {
        if (snapshots.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        try {
            var byFile = new LinkedHashMap<File, Map<String, PlayerProfile>>();
            var names = new HashMap<UUID, String>();
            var rows = new ArrayList<DatabaseState.ProfileEdit>(snapshots.size());
            for (var snapshot : snapshots) {
                var key = ProfileKey.fromPlayerProfile(snapshot);
                String name = snapshot.getPlayerName();
                var previous = names.putIfAbsent(key.getPlayerUUID(), name);
                if (previous != null && !previous.equals(name)) {
                    throw new IllegalArgumentException("Conflicting player names in the JSON checkpoint");
                }
                String type = key.getProfileType().getName();
                byFile.computeIfAbsent(profileFile(key.scope()), ignored -> new LinkedHashMap<>()).put(type, snapshot);
                rows.add(new DatabaseState.ProfileEdit(DatabaseState.Key.of(key.scope(), type),
                        PlayerProfileJsonSerializer.encodeRecord(PlayerProfileJsonSerializer.serialize(snapshot, Map.of()))));
            }
            var edit = new DatabaseState.Edit(List.copyOf(rows), List.of(), Map.copyOf(names));
            synchronized (io) {
                checkJournalCapacity();
                var entry = journal.append(edit);
                publications.put(entry, byFile.keySet());
                byFile.forEach((file, profiles) -> accepted.computeIfAbsent(file, ignored -> new HashMap<>()).putAll(profiles));
                io.queuePublication(byFile.keySet().toArray(File[]::new), () -> {
                    publish(edit);
                    DatabaseJournal.committed(entry);
                }, error -> logger.log(Level.WARNING, "JSON profile publication will retry. Recovery is saved in the journal.", error))
                        .thenRun(() -> releasePublication(entry, byFile));
            }
            return CompletableFuture.completedFuture(null);
        } catch (IOException error) {
            return CompletableFuture.failedFuture(new UncheckedIOException("Could not checkpoint the JSON player data", error));
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private void publish(DatabaseState.Edit edit) {
        if (edit.names() == null) {
            throw new IllegalStateException("Invalid JSON profile journal entry");
        }
        var changed = new LinkedHashMap<File, JsonConfiguration>();
        for (var row : edit.profiles()) {
            var key = row.key();
            var file = files.playerProfile(key.scopeType(), key.scopeName(), edit.names().get(key.player()));
            var document = changed.computeIfAbsent(file, FlatFileProfileStorage::readDocumentOrNew);
            var previous = profileSection(document, key.type());
            setSection(document, key.type(), PlayerProfileJsonSerializer.mergeStored(
                    previous == null ? Map.of() : sectionMap(previous), PlayerProfileJsonSerializer.decodeRecord(row.payload())));
        }
        changed.forEach(this::writeJournalDocument);
        for (var row : edit.globals()) {
            var file = files.globalProfile(row.player());
            var document = readDocumentOrNew(file);
            applyGlobalSnapshot(document, row.snapshot());
            writeJournalDocument(file, document);
        }
    }

    private void releasePublication(Path entry, Map<File, Map<String, PlayerProfile>> byFile) {
        synchronized (io) {
            publications.remove(entry);
            byFile.forEach((file, snapshots) -> {
                var buffered = accepted.get(file);
                if (buffered != null) {
                    snapshots.forEach((type, snapshot) -> buffered.remove(type, snapshot));
                    if (buffered.isEmpty()) {
                        accepted.remove(file);
                    }
                }
            });
        }
    }

    @Override
    public CompletableFuture<Void> writeProfile(PlayerProfile snapshot) {
        return writeProfiles(List.of(snapshot));
    }

    @Override
    public CompletableFuture<Void> writeProfiles(List<PlayerProfile> snapshots) {
        var byFile = new LinkedHashMap<File, List<PlayerProfile>>();
        for (var snapshot : snapshots) {
            File file = profileFile(ProfileKey.fromPlayerProfile(snapshot).scope());
            byFile.computeIfAbsent(file, ignored -> new ArrayList<>()).add(snapshot);
        }
        return queueProfileEdit(byFile.keySet().toArray(File[]::new), () -> {
            var changed = new LinkedHashMap<File, FileConfiguration>();
            byFile.forEach((file, profiles) -> {
                FileConfiguration document = readDocumentOrNew(file);
                for (var snapshot : profiles) {
                    String type = snapshot.getProfileType().getName();
                    var previous = profileSection(document, type);
                    var values = PlayerProfileJsonSerializer.serialize(snapshot,
                            previous == null ? Map.of() : sectionMap(previous));
                    if (previous != null || !values.isEmpty()) {
                        setSection(document, type, values);
                        changed.put(file, document);
                    }
                }
            });
            // Each file is published atomically. A later failure can leave earlier outgoing
            // copies published. The live source remains authoritative and a retry writes it again.
            changed.forEach(this::writeDocument);
        });
    }

    private CompletableFuture<Void> queueProfileEdit(File[] paths, Runnable edit) {
        synchronized (io) {
            for (var path : paths) {
                accepted.remove(path);
            }
            var queued = io.queueFilesAction(paths, edit);
            for (var path : paths) {
                ordinaryEdits.put(path, queued);
            }
            queued.whenComplete((ignored, failure) -> {
                synchronized (io) {
                    for (var path : paths) {
                        ordinaryEdits.remove(path, queued);
                    }
                }
            });
            return queued;
        }
    }

    @Override
    public CompletableFuture<List<String>> listProfileTypes(ProfileScope scope) {
        File file = profileFile(scope);
        return io.queueFileCallable(file, () -> {
            var document = documents.get(file, FlatFileProfileStorage::readDocument);
            return document == null ? List.of() : document.getKeys(false).stream().sorted().toList();
        });
    }

    @Override
    public CompletableFuture<Void> deleteProfiles(ProfileScope scope, List<ProfileType> types) {
        File file = profileFile(scope);
        return queueProfileEdit(new File[]{file}, () -> {
            var document = readDocument(file);
            if (document == null || types.stream().noneMatch(type -> document.contains(type.getName()))) {
                return;
            }
            types.forEach(type -> document.set(type.getName(), null));
            if (document.getKeys(false).isEmpty()) {
                deleteDocument(file);
            } else {
                writeDocument(file, document);
            }
        });
    }

    @Override
    public CompletableFuture<Void> deleteScope(ProfileScope scope) {
        File file = profileFile(scope);
        return queueProfileEdit(new File[]{file}, () -> deleteDocument(file));
    }

    @Override
    public CompletableFuture<Void> cloneProfiles(ProfileScope from, ProfileScope to, List<ProfileType> types) {
        File source = profileFile(from);
        File target = profileFile(to);
        if (source.equals(target)) {
            return CompletableFuture.completedFuture(null);
        }
        return queueProfileEdit(new File[]{source, target}, () -> {
            FileConfiguration sourceDocument = readDocumentOrNew(source);
            FileConfiguration targetDocument = readDocumentOrNew(target);
            boolean changed = false;
            for (var type : types) {
                var section = profileSection(sourceDocument, type.getName());
                if (section != null || targetDocument.contains(type.getName())) {
                    setSection(targetDocument, type.getName(), section == null ? Map.of() : sectionMap(section));
                    changed = true;
                }
            }
            if (changed) {
                if (targetDocument.getKeys(false).isEmpty()) {
                    deleteDocument(target);
                } else {
                    writeDocument(target, targetDocument);
                }
            }
        });
    }

    @Override
    public CompletableFuture<Void> cloneScope(ProfileScope from, ProfileScope to) {
        File source = profileFile(from);
        File target = profileFile(to);
        if (source.equals(target)) {
            return CompletableFuture.completedFuture(null);
        }
        return queueProfileEdit(new File[]{source, target}, () -> {
            if (readDocument(source) != null) {
                atomicWrite(target, temp -> Files.copy(source.toPath(), temp, StandardCopyOption.REPLACE_EXISTING));
                documents.invalidate(target);
            }
        });
    }

    @Override
    public CompletableFuture<Void> migratePlayerName(String oldName, String newName) {
        if (oldName.equals(newName)) {
            return CompletableFuture.completedFuture(null);
        }
        // Lists are obtained on a worker. Then reserve both paths of every move in the file queue.
        return CompletableFuture.supplyAsync(() -> findNameMoves(oldName, newName), io.getExecutor())
                .thenCompose(moves -> queueProfileEdit(
                        moves.stream().flatMap(move -> java.util.stream.Stream.of(move.from(), move.to())).toArray(File[]::new),
                        () -> moveProfiles(moves)));
    }

    private List<NameMove> findNameMoves(String oldName, String newName) {
        var moves = new java.util.LinkedHashSet<NameMove>();
        var oldFileName = files.legacyGlobalProfile(oldName).getName();
        var newFileName = files.legacyGlobalProfile(newName).getName();
        synchronized (io) {
            publications.values().stream().flatMap(Set::stream)
                    .filter(file -> file.getName().equals(oldFileName))
                    .forEach(file -> moves.add(new NameMove(file, new File(file.getParentFile(), newFileName))));
        }
        for (var type : ContainerType.values()) {
            for (String name : files.listContainers(type)) {
                moves.add(new NameMove(files.playerProfile(type, name, oldName), files.playerProfile(type, name, newName)));
            }
        }
        return List.copyOf(moves);
    }

    private void moveProfiles(List<NameMove> moves) {
        // Check every destination before moving any source profile.
        var pending = moves.stream().filter(move -> fileExists(move.from()))
                .filter(move -> !move.from().equals(move.to())).toList();
        for (NameMove move : pending) {
            if (fileExists(move.to())) {
                throw new IllegalStateException("Destination profile already exists: " + move.to());
            }
        }
        for (NameMove move : pending) {
            moveProfile(move.from(), move.to());
        }
    }

    private record NameMove(File from, File to) {
    }

    @Override
    public CompletableFuture<Optional<GlobalProfile>> readGlobalProfile(GlobalProfileKey key) {
        File uuidFile = files.globalProfile(key.getPlayerUUID());
        File oldFile = oldGlobalFile(key, uuidFile);
        return io.queueFiles(new File[]{uuidFile, oldFile}, () -> Optional.ofNullable(readGlobal(key, uuidFile, oldFile)));
    }

    @Override
    public CompletableFuture<Void> writeGlobalProfile(GlobalProfile.Snapshot snapshot) {
        File uuidFile = files.globalProfile(snapshot.uuid());
        return io.queueFileAction(uuidFile, () -> saveGlobal(uuidFile, readDocumentOrNew(uuidFile), snapshot));
    }

    @Override
    public CompletableFuture<GlobalProfile.Snapshot> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change) {
        File uuidFile = files.globalProfile(key.getPlayerUUID());
        File oldFile = oldGlobalFile(key, uuidFile);
        return io.queueFiles(new File[]{uuidFile, oldFile}, () -> {
            var profile = readGlobal(key, uuidFile, oldFile);
            if (profile == null) {
                profile = new GlobalProfile(key.getPlayerUUID(), key.getPlayerName(), "", false);
            }
            change.accept(profile);
            var snapshot = profile.snapshot();
            saveGlobal(uuidFile, readDocumentOrNew(uuidFile), snapshot);
            return snapshot;
        });
    }

    @Override
    public CompletableFuture<Void> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change,
                                                        List<InventoryProfileChange> inventoryChanges) {
        var byOwner = InventoryProfileChange.byOwner(inventoryChanges);
        var profileFiles = byOwner.keySet().stream().map(owner -> profileFile(owner.scope()))
                .collect(java.util.stream.Collectors.toSet());
        var uuidFile = files.globalProfile(key.getPlayerUUID());
        var oldFile = oldGlobalFile(key, uuidFile);
        var allFiles = new java.util.HashSet<>(profileFiles);
        allFiles.add(uuidFile);
        allFiles.add(oldFile);
        var acknowledged = new CompletableFuture<Void>();
        synchronized (io) {
            var published = io.queuePreparedPublication(allFiles.toArray(File[]::new), () -> {
                var rows = byOwner.entrySet().stream().map(entry -> {
                    var owner = entry.getKey();
                    var document = readDocument(profileFile(owner.scope()));
                    var section = document == null ? null : profileSection(document, owner.getProfileType().getName());
                    return InventoryProfileChange.edit(owner, entry.getValue(), section == null ? Map.of() : sectionMap(section));
                }).toList();
                var current = readGlobal(key, uuidFile, oldFile);
                var global = current == null ? new GlobalProfile(key.getPlayerUUID(), key.getPlayerName(), "", false) : current;
                var before = global.snapshot();
                change.accept(global);
                var after = global.snapshot();
                var globalEdits = before.equals(after) ? List.<DatabaseState.GlobalEdit>of()
                        : List.of(new DatabaseState.GlobalEdit(key.getPlayerUUID(), after));
                var edit = new DatabaseState.Edit(rows, globalEdits, Map.of(key.getPlayerUUID(), key.getPlayerName()));
                Path journalEntry;
                synchronized (io) {
                    // A synchronous checkpoint submitted after this edit has already reserved the journal.
                    // Refuse a stale draft rather than publishing two overlapping writes out of order.
                    if (profileFiles.stream().anyMatch(accepted::containsKey)) {
                        throw InventoryProfileChange.conflict();
                    }
                    checkJournalCapacity();
                    try {
                        journalEntry = journal.append(edit);
                    } catch (IOException error) {
                        throw new UncheckedIOException("Could not journal the JSON inventory edit", error);
                    }
                    publications.put(journalEntry, allFiles);
                }
                acknowledged.complete(null);
                return () -> {
                    publish(edit);
                    DatabaseJournal.committed(journalEntry);
                    synchronized (io) {
                        publications.remove(journalEntry);
                    }
                };
            }, error -> logger.log(Level.WARNING, "JSON inventory edit publication will retry from its journal.", error));
            published.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    acknowledged.completeExceptionally(failure);
                }
            });
        }
        return acknowledged;
    }

    @Override
    public CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key) {
        File uuidFile = files.globalProfile(key.getPlayerUUID());
        File oldFile = oldGlobalFile(key, uuidFile);
        return io.queueFilesAction(new File[]{uuidFile, oldFile}, () -> {
            if (readGlobal(key, uuidFile, oldFile) == null) {
                throw new IllegalStateException("No global profile exists for " + key.getPlayerUUID());
            }
            deleteDocument(uuidFile);
        });
    }

    private File oldGlobalFile(GlobalProfileKey key, File uuidFile) {
        String name = key.getPlayerName();
        return name == null || name.isBlank() ? uuidFile : files.legacyGlobalProfile(name);
    }

    private GlobalProfile readGlobal(GlobalProfileKey key, File uuidFile, File oldFile) {
        FileConfiguration document = readDocument(uuidFile);
        if (document == null && !uuidFile.equals(oldFile)) {
            document = readDocument(oldFile);
            if (document != null) {
                moveProfile(oldFile, uuidFile);
            }
        }
        return document == null ? null : new GlobalProfile(key.getPlayerUUID(),
                document.getString("playerData.lastKnownName", ""),
                document.getString("playerData.lastWorld", ""),
                document.getBoolean("playerData.loadOnLogin"), document.getString("playerData.inventoryReloads", ""));
    }

    private void saveGlobal(File file, FileConfiguration document, GlobalProfile.Snapshot snapshot) {
        applyGlobalSnapshot(document, snapshot);
        writeDocument(file, document);
    }

    private static void applyGlobalSnapshot(FileConfiguration document, GlobalProfile.Snapshot snapshot) {
        document.set("playerData.lastKnownName", snapshot.lastKnownName());
        document.set("playerData.lastWorld", snapshot.lastWorld());
        document.set("playerData.loadOnLogin", snapshot.loadOnLogin());
        document.set("playerData.inventoryReloads", snapshot.inventoryReloads().isEmpty() ? null : snapshot.inventoryReloads());
    }

    @Override
    public CompletableFuture<List<String>> listContainers(ContainerType type) {
        return CompletableFuture.supplyAsync(() -> files.listContainers(type), io.getExecutor());
    }

    @Override
    public CompletableFuture<List<String>> listPlayerNames(ContainerType type, String name) {
        return CompletableFuture.supplyAsync(() -> files.listPlayerProfiles(type, name), io.getExecutor());
    }

    @Override
    public CompletableFuture<List<UUID>> listGlobalPlayerIds() {
        return CompletableFuture.supplyAsync(this::listGlobalIds, io.getExecutor());
    }

    private List<UUID> listGlobalIds() {
        List<UUID> ids = new ArrayList<>();
        for (String name : files.listGlobalProfiles()) {
            try {
                UUID id = UUID.fromString(name);
                if (id.toString().equalsIgnoreCase(name)) {
                    ids.add(id);
                }
            } catch (IllegalArgumentException legacyName) {
                // Legacy name-keyed profiles require a known player's identity to load.
            }
        }
        return List.copyOf(ids);
    }

    @Override
    public CompletableFuture<Map<UUID, String>> readPlayerNames() {
        File index = files.nameIndex();
        return io.queueFileCallable(index, () -> {
            if (!fileExists(index)) {
                return Map.of();
            }
            try (var reader = Files.newBufferedReader(index.toPath())) {
                Object document = new JSONParser(JSONParser.DEFAULT_PERMISSIVE_MODE).parse(reader);
                if (!(document instanceof Map<?, ?> entries)) {
                    throw new IllegalStateException("Invalid player name index: expected a JSON object");
                }
                var names = new HashMap<UUID, String>();
                for (var entry : entries.entrySet()) {
                    try {
                        if (entry.getValue() instanceof String name && !name.isBlank()) {
                            names.put(UUID.fromString((String) entry.getKey()), name);
                        }
                    } catch (IllegalArgumentException invalid) {
                        Logging.warning("Ignored a player name index entry with an invalid UUID");
                    }
                }
                return Map.copyOf(names);
            } catch (IOException error) {
                throw new UncheckedIOException("Could not read the player name index", error);
            } catch (net.minidev.json.parser.ParseException error) {
                throw new IllegalStateException("Invalid player name index", error);
            }
        });
    }

    @Override
    public CompletableFuture<Void> writePlayerNames(Map<UUID, String> names) {
        File index = files.nameIndex();
        var document = new LinkedHashMap<String, String>();
        names.forEach((uuid, name) -> document.put(uuid.toString(), name));
        return io.queueFileAction(index, () ->
                atomicWrite(index, temp -> Files.writeString(temp, JSONValue.toJSONString(document))));
    }

    @Override
    public void clearReadCache() {
        documents.invalidateAll();
    }

    @Override
    public Map<String, CacheStats> getCacheStats() {
        return Map.of("playerFileCache", documents.stats());
    }

    private File profileFile(ProfileScope scope) {
        var container = scope.container();
        return files.playerProfile(container.getContainerType(), container.getDataName(), scope.player().getPlayerName());
    }

    private static ConfigurationSection profileSection(FileConfiguration document, String type) {
        var section = document.getConfigurationSection(type);
        if (section == null && document.contains(type)) {
            throw new IllegalStateException("Invalid profile type record: " + type);
        }
        return section;
    }

    private static void setSection(FileConfiguration document, String key, Map<String, Object> values) {
        if (values.isEmpty()) {
            document.set(key, null);
        } else {
            document.createSection(key, values);
        }
    }

    private static JsonConfiguration readDocument(File file) {
        if (!fileExists(file)) {
            return null;
        }
        JsonConfiguration json = new JsonConfiguration();
        json.options().continueOnSerializationError(false);
        try {
            json.load(file);
            return json;
        } catch (IOException error) {
            throw new UncheckedIOException("Could not read profile " + file, error);
        } catch (InvalidConfigurationException error) {
            throw new IllegalStateException("Invalid profile JSON: " + file, error);
        }
    }

    private static JsonConfiguration readDocumentOrNew(File file) {
        JsonConfiguration document = readDocument(file);
        return document == null ? new JsonConfiguration() : document;
    }

    DatabaseState exportForMariaDb() {
        var names = new HashMap<>(readPlayerNames().join());
        var globals = new LinkedHashMap<UUID, GlobalProfile.Snapshot>();
        for (UUID uuid : listGlobalIds()) {
            var metadata = readDocument(files.globalProfile(uuid));
            var snapshot = globalSnapshot(uuid, metadata);
            globals.put(uuid, snapshot);
            if (!snapshot.lastKnownName().isBlank()) {
                names.putIfAbsent(uuid, snapshot.lastKnownName());
            }
        }
        var owners = new HashMap<String, UUID>();
        names.forEach((uuid, name) -> {
            if (owners.putIfAbsent(name.toLowerCase(Locale.ROOT), uuid) != null) {
                throw new IllegalStateException("More than one UUID owns the JSON player name " + name);
            }
        });
        for (String name : files.listGlobalProfiles()) {
            if (parseUuid(name).isEmpty()) {
                UUID owner = resolveExportOwner(name, owners);
                var snapshot = globalSnapshot(owner, readDocument(files.legacyGlobalProfile(name)));
                if (globals.putIfAbsent(owner, snapshot) != null) {
                    throw new IllegalStateException("Multiple JSON global files exist for " + owner);
                }
            }
        }
        var profiles = new LinkedHashMap<DatabaseState.Key, String>();
        for (var type : ContainerType.values()) {
            for (String scope : files.listContainers(type)) {
                for (String name : files.listPlayerProfiles(type, scope)) {
                    UUID owner = resolveExportOwner(name, owners);
                    var document = readDocument(files.playerProfile(type, scope, name));
                    for (String mode : document.getKeys(false)) {
                        var section = profileSection(document, mode);
                        var payload = PlayerProfileJsonSerializer.encodeRecord(sectionMap(section));
                        var key = new DatabaseState.Key(owner, type, scope, mode);
                        if (profiles.putIfAbsent(key, payload) != null) {
                            throw new IllegalStateException("Multiple JSON profiles resolve to " + key);
                        }
                    }
                }
            }
        }
        return new DatabaseState(profiles, globals, names);
    }

    private static GlobalProfile.Snapshot globalSnapshot(UUID uuid, FileConfiguration document) {
        return new GlobalProfile.Snapshot(uuid, document.getString("playerData.lastKnownName", ""),
                document.getString("playerData.lastWorld", ""), document.getBoolean("playerData.loadOnLogin"),
                document.getString("playerData.inventoryReloads", ""));
    }

    private static UUID resolveExportOwner(String name, Map<String, UUID> owners) {
        return parseUuid(name).orElseGet(() -> {
            var uuid = owners.get(name.toLowerCase(Locale.ROOT));
            if (uuid == null) {
                throw new IllegalStateException("No UUID is known for the JSON profile " + name);
            }
            return uuid;
        });
    }

    private static Optional<UUID> parseUuid(String name) {
        try {
            UUID uuid = UUID.fromString(name);
            return uuid.toString().equalsIgnoreCase(name) ? Optional.of(uuid) : Optional.empty();
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private static boolean fileExists(File file) {
        try {
            var attributes = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                throw new IOException("Expected a regular profile file: " + file);
            }
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        } catch (IOException error) {
            throw new UncheckedIOException("Could not inspect profile " + file, error);
        }
    }

    private void writeDocument(File file, FileConfiguration document) {
        atomicWrite(file, temp -> document.save(temp.toFile()));
        documents.invalidate(file);
    }

    private void writeJournalDocument(File file, JsonConfiguration document) {
        document.options().continueOnSerializationError(false);
        atomicWrite(file, temp -> {
            document.save(temp.toFile());
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        });
        documents.invalidate(file);
    }

    private void deleteDocument(File file) {
        try {
            if (fileExists(file)) {
                Files.delete(file.toPath());
            }
            documents.invalidate(file);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not delete profile " + file, error);
        }
    }

    private void moveProfile(File from, File to) {
        try {
            Files.move(from.toPath(), to.toPath());
            documents.invalidate(from);
            documents.invalidate(to);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not migrate profile " + from + " to " + to, error);
        }
    }

    private static void atomicWrite(File file, FileWriter writer) {
        Path path = file.toPath();
        try {
            Files.createDirectories(path.getParent());
            Path temp = Files.createTempFile(path.getParent(), ".profile-", ".tmp");
            try {
                writer.write(temp);
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException error) {
            throw new UncheckedIOException("Could not write profile " + file, error);
        }
    }

    @FunctionalInterface
    private interface FileWriter {
        void write(Path temp) throws IOException;
    }
}
