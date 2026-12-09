package org.mvplugins.multiverse.inventories.profile;

import com.zaxxer.hikari.HikariDataSource;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope;
import org.mvplugins.multiverse.inventories.profile.key.ProfileType;

import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** UUID-keyed MariaDB persistence. All JDBC operations run on database workers. */
final class MariaDbProfileStorage implements ProfileStorage, AutoCloseable {

    private static final String SCOPE = "player_uuid = ? AND scope_type = ? AND scope_name = ?";
    private static final String RECORD = SCOPE + " AND profile_type = ?";

    private final HikariDataSource pool;
    private final OrderedDatabaseExecutor queue;
    private final MariaDbSchema schema;
    private final int queryTimeoutSeconds;
    private final String activationTable;
    private final String databaseName;
    private final List<String> historyTables;
    private Connection writerLease;
    private long leaseConnectionId;

    private MariaDbProfileStorage(MariaDbStorageSettings settings) {
        pool = settings.openPool();
        schema = new MariaDbSchema(settings);
        queue = new OrderedDatabaseExecutor(settings.poolSize(), settings.queueCapacity(), settings.drainTimeout());
        queryTimeoutSeconds = settings.queryTimeoutSeconds();
        activationTable = settings.tablePrefix() + "activation";
        databaseName = settings.database();
        String prefix = settings.tablePrefix();
        historyTables = List.of(prefix + "history_version", prefix + "history_payloads", prefix + "history_snapshots");
    }

    static CompletableFuture<MariaDbProfileStorage> initialize(MariaDbStorageSettings settings) {
        return connect(settings, SchemaMode.INITIALIZE);
    }

    static CompletableFuture<MariaDbProfileStorage> open(MariaDbStorageSettings settings) {
        return connect(settings, SchemaMode.VERIFY);
    }

    static CompletableFuture<MariaDbProfileStorage> openForStartup(MariaDbStorageSettings settings) {
        return connect(settings, SchemaMode.DEFER);
    }

    private enum SchemaMode { INITIALIZE, VERIFY, DEFER }

    private static CompletableFuture<MariaDbProfileStorage> connect(MariaDbStorageSettings settings, SchemaMode mode) {
        final MariaDbProfileStorage storage;
        try {
            storage = new MariaDbProfileStorage(settings);
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(error);
        }
        return storage.submit("verify schema", List.of(), false, queries -> {
            if (!"MariaDB".equalsIgnoreCase(queries.connection().getMetaData().getDatabaseProductName())) {
                throw new IllegalStateException("This InventoryNexus provider requires a MariaDB server");
            }
            switch (mode) {
                case INITIALIZE -> storage.schema.initialize(queries);
                case VERIFY -> storage.schema.verify(queries);
                case DEFER -> { }
            }
            return storage;
        }).whenCompleteAsync((result, failure) -> {
            if (failure != null) {
                storage.close();
            }
        });
    }

    CompletableFuture<Void> initializeForStartup() {
        return maintenance("initialize profile tables", queries -> {
            schema.initialize(queries);
            return null;
        });
    }

    CompletableFuture<Void> openInstallation(UUID installation, Path backupDirectory, DatabaseJournal journal,
                                             Consumer<Path> backupSaved) {
        return maintenance("open the active installation", queries -> {
            requireInstallation(queries, installation);
            if (schema.version(queries) == 1) {
                backupSaved.accept(backup(queries, installation, backupDirectory, journal, "before-schema-2", null));
                schema.upgradeVersionOne(queries, databaseName);
            }
            schema.verify(queries);
            return null;
        });
    }

    CompletableFuture<Void> resetInstallation(UUID installation, UUID request, Path backupDirectory, DatabaseJournal journal,
                                              Consumer<Path> backupSaved) {
        return maintenance("reset InventoryNexus tables", queries -> {
            requireInstallation(queries, installation);
            schema.verify(queries);
            backupSaved.accept(backup(queries, installation, backupDirectory, journal, "before-seasonal-reset", request));
            return transaction(queries, tx -> {
                var presentHistory = existingHistoryTables(tx);
                // Delete referencing rows before their binary payloads.
                for (String table : List.of(historyTables.getLast(), historyTables.get(1),
                        schema.profiles, schema.globals, schema.names)) {
                    if (!historyTables.contains(table) || presentHistory.contains(table)) {
                        tx.execute("DELETE FROM " + MariaDbBackup.quote(table));
                    }
                }
                return null;
            });
        });
    }

    private Path backup(MariaDbQueries queries, UUID installation, Path directory, DatabaseJournal journal,
                        String reason, UUID resetRequest) throws SQLException {
        return transaction(queries, tx -> {
            var tables = new ArrayList<>(schema.tables());
            tables.add(activationTable);
            tables.addAll(existingHistoryTables(tx));
            return MariaDbBackup.write(tx, tables, directory, journal, installation, reason, resetRequest);
        });
    }

    private List<String> existingHistoryTables(MariaDbQueries queries) throws SQLException {
        var present = queries.read("""
                SELECT TABLE_NAME, ENGINE FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN (?, ?, ?)
                """, row -> {
            if (!"InnoDB".equalsIgnoreCase(row.getString(2))) {
                throw new IllegalStateException("InventoryNexus startup maintenance requires InnoDB history tables");
            }
            return row.getString(1);
        }, historyTables.toArray());
        return historyTables.stream().filter(present::contains).toList();
    }

    private <T> CompletableFuture<T> maintenance(String operation, Work<T> work) {
        return queue.submit(List.of(), () -> {
            if (writerLease == null) {
                throw new IllegalStateException("InventoryNexus startup maintenance requires the database writer lease");
            }
            try {
                var queries = new MariaDbQueries(writerLease, queryTimeoutSeconds);
                verifyWriterLease(queries);
                return work.run(queries);
            } catch (SQLException error) {
                throw new SqlOperationFailure(operation, error);
            }
        });
    }

    private static <T> T transaction(MariaDbQueries queries, Work<T> work) throws SQLException {
        var connection = queries.connection();
        int isolation = connection.getTransactionIsolation();
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setAutoCommit(false);
        boolean finished = false;
        try {
            T value = work.run(queries);
            connection.commit();
            finished = true;
            return value;
        } catch (SQLException | RuntimeException failure) {
            try {
                connection.rollback();
                finished = true;
            } catch (SQLException rollbackError) {
                failure.addSuppressed(rollbackError);
            }
            throw failure;
        } finally {
            // The startup failure closes the pool if rollback leaves the transaction open.
            if (finished) {
                connection.setAutoCommit(true);
                connection.setTransactionIsolation(isolation);
            }
        }
    }

    @Override
    public CompletableFuture<Optional<PlayerProfile>> readProfile(ProfileKey key) {
        return submit("read profile", key.getPlayerUUID(), false, queries -> readPayload(queries, key.scope(), key.getProfileType())
                .map(PlayerProfileJsonSerializer::decodeRecord)
                .filter(values -> !values.isEmpty())
                .map(values -> PlayerProfileJsonSerializer.deserialize(key, values)));
    }

    @Override
    public CompletableFuture<Void> writeProfile(PlayerProfile snapshot) {
        var key = ProfileKey.fromPlayerProfile(snapshot);
        return submit("write profile", key.getPlayerUUID(), true, queries -> {
            var previous = readPayload(queries, key.scope(), key.getProfileType())
                    .map(PlayerProfileJsonSerializer::decodeRecord).orElseGet(Map::of);
            var values = PlayerProfileJsonSerializer.serialize(snapshot, previous);
            if (values.isEmpty()) {
                deleteRecord(queries, key.scope(), key.getProfileType());
            } else {
                saveRecord(queries, key.scope(), key.getProfileType().getName(), PlayerProfileJsonSerializer.encodeRecord(values));
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<List<String>> listProfileTypes(ProfileScope scope) {
        return submit("list profile types", scope.player().getPlayerUUID(), false, queries -> queries.read(
                "SELECT profile_type FROM " + schema.profiles + " WHERE " + SCOPE + " ORDER BY profile_type",
                row -> row.getString(1), scopeParameters(scope)));
    }

    @Override
    public CompletableFuture<Void> deleteProfiles(ProfileScope scope, List<ProfileType> types) {
        List<ProfileType> selection = List.copyOf(types);
        return submit("delete profiles", scope.player().getPlayerUUID(), true, queries -> {
            for (ProfileType type : selection) {
                deleteRecord(queries, scope, type);
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> deleteScope(ProfileScope scope) {
        return submit("delete profile scope", scope.player().getPlayerUUID(), true, queries -> {
            deleteScope(queries, scope);
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> cloneProfiles(ProfileScope from, ProfileScope to, List<ProfileType> types) {
        if (from.equals(to) || types.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        List<ProfileType> selection = List.copyOf(types);
        return submit("clone profiles", players(from, to), true, queries -> {
            for (ProfileType type : selection) {
                var payload = readPayload(queries, from, type);
                if (payload.isPresent()) {
                    PlayerProfileJsonSerializer.decodeRecord(payload.get());
                    saveRecord(queries, to, type.getName(), payload.get());
                } else {
                    deleteRecord(queries, to, type);
                }
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> cloneScope(ProfileScope from, ProfileScope to) {
        if (from.equals(to)) {
            return CompletableFuture.completedFuture(null);
        }
        return submit("clone profile scope", players(from, to), true, queries -> {
            var records = queries.read("SELECT profile_type, payload FROM " + schema.profiles + " WHERE " + SCOPE,
                    row -> new StoredProfile(row.getString(1), row.getString(2)), scopeParameters(from));
            if (!records.isEmpty()) {
                records.forEach(record -> PlayerProfileJsonSerializer.decodeRecord(record.payload()));
                deleteScope(queries, to);
                for (StoredProfile record : records) {
                    saveRecord(queries, to, record.type(), record.payload());
                }
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<Void> migratePlayerName(String oldName, String newName) {
        // A name change needs no profile rewrite when records are keyed by UUID.
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Optional<GlobalProfile>> readGlobalProfile(GlobalProfileKey key) {
        return submit("read global profile", key.getPlayerUUID(), false, queries -> readGlobal(queries, key.getPlayerUUID(), false));
    }

    @Override
    public CompletableFuture<Void> writeGlobalProfile(GlobalProfile.Snapshot snapshot) {
        return submit("write global profile", snapshot.uuid(), true, queries -> {
            saveGlobal(queries, snapshot);
            return null;
        });
    }

    @Override
    public CompletableFuture<GlobalProfile.Snapshot> modifyGlobalProfile(GlobalProfileKey key, Consumer<GlobalProfile> change) {
        return submit("modify global profile", key.getPlayerUUID(), true, queries -> {
            var profile = readGlobal(queries, key.getPlayerUUID(), true)
                    .orElseGet(() -> new GlobalProfile(key.getPlayerUUID(), key.getPlayerName(), "", false));
            change.accept(profile);
            var snapshot = profile.snapshot();
            saveGlobal(queries, snapshot);
            return snapshot;
        });
    }

    @Override
    public CompletableFuture<Void> deleteGlobalProfile(GlobalProfileKey key) {
        return submit("delete global profile", key.getPlayerUUID(), true, queries -> {
            if (queries.execute("DELETE FROM " + schema.globals + " WHERE player_uuid = ?", key.getPlayerUUID().toString()) == 0) {
                throw new IllegalStateException("No global profile exists for " + key.getPlayerUUID());
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<List<String>> listContainers(ContainerType type) {
        return submit("list profile scopes", List.of(), false, queries -> queries.read(
                "SELECT DISTINCT scope_name FROM " + schema.profiles + " WHERE scope_type = ? ORDER BY scope_name",
                row -> row.getString(1), type.name()));
    }

    @Override
    public CompletableFuture<List<String>> listPlayerNames(ContainerType type, String name) {
        return submit("list scope players", List.of(), false, queries -> queries.read("""
                SELECT DISTINCT COALESCE(n.player_name, p.player_uuid) AS public_name FROM %s p
                LEFT JOIN %s n ON p.player_uuid = n.player_uuid
                WHERE p.scope_type = ? AND p.scope_name = ? ORDER BY public_name
                """.formatted(schema.profiles, schema.names), row -> row.getString(1), type.name(), name));
    }

    @Override
    public CompletableFuture<List<UUID>> listGlobalPlayerIds() {
        return submit("list global profiles", List.of(), false, queries -> queries.read(
                "SELECT player_uuid FROM " + schema.globals + " ORDER BY player_uuid",
                row -> UUID.fromString(row.getString(1))));
    }

    @Override
    public CompletableFuture<Map<UUID, String>> readPlayerNames() {
        return submit("read player name index", List.of(), false, this::readNames);
    }

    @Override
    public CompletableFuture<Void> writePlayerNames(Map<UUID, String> names) {
        var snapshot = Map.copyOf(names);
        return submit("write player name index", List.of(), true, queries -> {
            saveNames(queries, snapshot);
            return null;
        });
    }

    private Map<UUID, String> readNames(MariaDbQueries queries) throws SQLException {
        var names = new LinkedHashMap<UUID, String>();
        queries.read("SELECT player_uuid, player_name FROM " + schema.names, row -> {
            names.put(UUID.fromString(row.getString(1)), row.getString(2));
            return Boolean.TRUE;
        });
        return Map.copyOf(names);
    }

    private void saveNames(MariaDbQueries queries, Map<UUID, String> snapshot) throws SQLException {
        queries.execute("DELETE FROM " + schema.names);
        insertNames(queries, snapshot);
    }

    private void insertNames(MariaDbQueries queries, Map<UUID, String> snapshot) throws SQLException {
        if (!snapshot.isEmpty()) {
            var rows = snapshot.entrySet().stream().map(entry -> new Object[]{entry.getKey().toString(),
                    entry.getValue(), entry.getValue().toLowerCase(Locale.ROOT)}).toList();
            queries.batch("INSERT INTO " + schema.names + " (player_uuid, player_name, normalized_name) VALUES (?, ?, ?)", rows);
        }
    }

    CompletableFuture<DatabaseState> readState() {
        return submit("load gameplay profiles", List.of(), true, this::readState);
    }

    private DatabaseState readState(MariaDbQueries queries) throws SQLException {
        var profiles = new LinkedHashMap<DatabaseState.Key, String>();
        queries.read("SELECT player_uuid, scope_type, scope_name, profile_type, payload FROM " + schema.profiles, row -> {
            var key = new DatabaseState.Key(UUID.fromString(row.getString(1)), ContainerType.valueOf(row.getString(2)),
                    row.getString(3), row.getString(4));
            profiles.put(key, row.getString(5));
            return Boolean.TRUE;
        });
        var globals = new LinkedHashMap<UUID, GlobalProfile.Snapshot>();
        queries.read("SELECT player_uuid, last_known_name, last_world, load_on_login, inventory_reloads FROM " + schema.globals, row -> {
            UUID player = UUID.fromString(row.getString(1));
            globals.put(player, new GlobalProfile.Snapshot(player, row.getString(2), row.getString(3), row.getBoolean(4),
                    row.getString(5)));
            return Boolean.TRUE;
        });
        return new DatabaseState(profiles, globals, readNames(queries));
    }

    CompletableFuture<Void> verifyInstallation(UUID installation, DatabaseState initial) {
        if (initial == null) {
            return submit("verify MariaDB cutover", List.of(), false, queries -> {
                if (!readInstallation(queries).filter(installation::equals).isPresent()) {
                    throw new IllegalStateException("This database is not initialized for this InventoryNexus folder");
                }
                return null;
            });
        }
        return submit("prepare MariaDB cutover", List.of(), false, queries -> {
            queries.execute("CREATE TABLE IF NOT EXISTS " + activationTable
                    + " (singleton TINYINT NOT NULL PRIMARY KEY CHECK (singleton = 1), installation_id CHAR(36) NOT NULL) ENGINE=InnoDB");
            return null;
        }).thenCompose(ignored -> submit("initialize MariaDB gameplay data", List.of(), true, queries -> {
            var installed = readInstallation(queries);
            if (installed.isPresent()) {
                if (!installed.get().equals(installation)) {
                    throw new IllegalStateException("This database belongs to a different InventoryNexus folder");
                }
                return null;
            }
            var state = readState(queries);
            if (!state.profiles().isEmpty() || !state.globals().isEmpty() || !state.names().isEmpty()) {
                throw new IllegalStateException("The MariaDB tables already contain data and cannot be initialized");
            }
            apply(queries, new DatabaseState.Edit(initial.profiles().entrySet().stream()
                    .map(entry -> new DatabaseState.ProfileEdit(entry.getKey(), entry.getValue())).toList(),
                    initial.globals().entrySet().stream().map(entry -> new DatabaseState.GlobalEdit(entry.getKey(), entry.getValue())).toList(),
                    initial.names()));
            if (!initial.equals(readState(queries))) {
                throw new IllegalStateException("MariaDB cutover verification did not match the source profiles");
            }
            queries.execute("INSERT INTO " + activationTable + " (singleton, installation_id) VALUES (1, ?)", installation.toString());
            return null;
        }));
    }

    CompletableFuture<Void> acquireWriterLease() {
        return CompletableFuture.runAsync(() -> {
            try {
                var connection = pool.getConnection();
                try {
                    var queries = new MariaDbQueries(connection, queryTimeoutSeconds);
                    if (!queries.read("SELECT GET_LOCK(SHA2(CONCAT(DATABASE(), '/', ?), 256), 0)",
                            row -> row.getInt(1) == 1, activationTable).getFirst()) {
                        throw new IllegalStateException("Another InventoryNexus server owns these MariaDB tables");
                    }
                    leaseConnectionId = queries.read("SELECT CONNECTION_ID()", row -> row.getLong(1)).getFirst();
                    writerLease = connection;
                } catch (SQLException | RuntimeException error) {
                    connection.close();
                    throw error;
                }
            } catch (SQLException error) {
                throw new IllegalStateException("Could not acquire the MariaDB writer lease (SQL state " + error.getSQLState() + ")");
            }
        });
    }

    private Optional<UUID> readInstallation(MariaDbQueries queries) throws SQLException {
        return queries.read("SELECT installation_id FROM " + activationTable + " WHERE singleton = 1",
                row -> UUID.fromString(row.getString(1))).stream().findFirst();
    }

    private void requireInstallation(MariaDbQueries queries, UUID installation) throws SQLException {
        if (readInstallation(queries).filter(installation::equals).isEmpty()) {
            throw new IllegalStateException("This database is not initialized for this InventoryNexus folder");
        }
    }

    CompletableFuture<Void> apply(DatabaseState.Edit edit) {
        return submit("commit pending profile changes", List.of(), true, queries -> {
            verifyWriterLease(queries);
            apply(queries, edit);
            return null;
        });
    }

    CompletableFuture<Void> checkOnline(UUID player) {
        return submit("check MariaDB before player login", player, false, queries -> {
            verifyWriterLease(queries);
            return null;
        });
    }

    private void verifyWriterLease(MariaDbQueries queries) throws SQLException {
        if (writerLease != null && !queries.read("SELECT IS_USED_LOCK(SHA2(CONCAT(DATABASE(), '/', ?), 256)) = ?",
                row -> row.getBoolean(1), activationTable, leaseConnectionId).getFirst()) {
            throw new IllegalStateException("The MariaDB writer lease was lost. Restart InventoryNexus to replay pending writes.");
        }
    }

    private void apply(MariaDbQueries queries, DatabaseState.Edit edit) throws SQLException {
        for (var row : edit.profiles()) {
            if (row.payload() == null) {
                queries.execute("DELETE FROM " + schema.profiles + " WHERE " + RECORD, scopeParameters(row.key().scope(), row.key().type()));
            } else {
                saveRecord(queries, row.key().scope(), row.key().type(), row.payload());
            }
        }
        for (var row : edit.globals()) {
            if (row.snapshot() == null) {
                queries.execute("DELETE FROM " + schema.globals + " WHERE player_uuid = ?", row.player().toString());
            } else {
                saveGlobal(queries, row.snapshot());
            }
        }
        if (edit.names() != null) {
            saveNames(queries, edit.names());
        }
        if (edit.nameChanges() != null) {
            applyNameChanges(queries, edit.nameChanges());
        }
    }

    private void applyNameChanges(MariaDbQueries queries, Map<UUID, String> changes) throws SQLException {
        if (changes.size() == 1) {
            var row = changes.entrySet().iterator().next();
            String uuid = row.getKey().toString();
            String name = row.getValue();
            if (queries.execute("UPDATE " + schema.names + " SET player_name = ?, normalized_name = ? WHERE player_uuid = ?",
                    name, name.toLowerCase(Locale.ROOT), uuid) == 0
                    && queries.read("SELECT player_uuid FROM " + schema.names + " WHERE player_uuid = ?",
                            result -> result.getString(1), uuid).isEmpty()) {
                insertNames(queries, changes);
            }
        } else if (!changes.isEmpty()) {
            // Release the touched aliases together so a rename can hand an old alias to another UUID.
            queries.batch("DELETE FROM " + schema.names + " WHERE player_uuid = ?",
                    changes.keySet().stream().map(uuid -> new Object[]{uuid.toString()}).toList());
            insertNames(queries, changes);
        }
    }

    Diagnostics diagnostics() {
        var metrics = pool.getHikariPoolMXBean();
        return new Diagnostics(MariaDbSchema.VERSION, metrics.getActiveConnections(), metrics.getIdleConnections(), queue.pending());
    }

    record Diagnostics(int schemaVersion, int activeConnections, int idleConnections, int pendingOperations) {
    }

    private record StoredProfile(String type, String payload) {
    }

    private Optional<String> readPayload(MariaDbQueries queries, ProfileScope scope, ProfileType type) throws SQLException {
        return queries.read("SELECT payload FROM " + schema.profiles + " WHERE " + RECORD,
                row -> row.getString(1), scopeParameters(scope, type.getName())).stream().findFirst();
    }

    private void saveRecord(MariaDbQueries queries, ProfileScope scope, String type, String payload) throws SQLException {
        queries.execute("""
                INSERT INTO %s (player_uuid, scope_type, scope_name, profile_type, payload) VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE payload = VALUES(payload)
                """.formatted(schema.profiles), scopeParameters(scope, type, payload));
    }

    private void deleteRecord(MariaDbQueries queries, ProfileScope scope, ProfileType type) throws SQLException {
        queries.execute("DELETE FROM " + schema.profiles + " WHERE " + RECORD, scopeParameters(scope, type.getName()));
    }

    private void deleteScope(MariaDbQueries queries, ProfileScope scope) throws SQLException {
        queries.execute("DELETE FROM " + schema.profiles + " WHERE " + SCOPE, scopeParameters(scope));
    }

    private Optional<GlobalProfile> readGlobal(MariaDbQueries queries, UUID player, boolean lockForWrite) throws SQLException {
        return queries.read("SELECT last_known_name, last_world, load_on_login, inventory_reloads FROM " + schema.globals
                        + " WHERE player_uuid = ?" + (lockForWrite ? " FOR UPDATE" : ""),
                row -> new GlobalProfile(player, row.getString(1), row.getString(2), row.getBoolean(3), row.getString(4)), player.toString())
                .stream().findFirst();
    }

    private void saveGlobal(MariaDbQueries queries, GlobalProfile.Snapshot snapshot) throws SQLException {
        queries.execute("""
                INSERT INTO %s (player_uuid, last_known_name, last_world, load_on_login, inventory_reloads) VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE last_known_name = VALUES(last_known_name), last_world = VALUES(last_world),
                    load_on_login = VALUES(load_on_login), inventory_reloads = VALUES(inventory_reloads)
                """.formatted(schema.globals), snapshot.uuid().toString(), snapshot.lastKnownName(),
                snapshot.lastWorld(), snapshot.loadOnLogin(), snapshot.inventoryReloads());
    }

    private static List<UUID> players(ProfileScope from, ProfileScope to) {
        return List.of(from.player().getPlayerUUID(), to.player().getPlayerUUID());
    }

    private static Object[] scopeParameters(ProfileScope scope, Object... extra) {
        Object[] parameters = Arrays.copyOf(new Object[]{scope.player().getPlayerUUID().toString(),
                scope.container().getContainerType().name(), scope.container().getDataName()}, 3 + extra.length);
        System.arraycopy(extra, 0, parameters, 3, extra.length);
        return parameters;
    }

    private <T> CompletableFuture<T> submit(String operation, UUID player, boolean transactional, Work<T> work) {
        return submit(operation, List.of(player), transactional, work);
    }

    private <T> CompletableFuture<T> submit(String operation, List<UUID> players, boolean transactional, Work<T> work) {
        return queue.submit(players, () -> withConnection(operation, transactional, work));
    }

    <T> T withHistoryConnection(String operation, boolean transactional, Work<T> work) {
        return withConnection(operation, transactional, queries -> {
            verifyWriterLease(queries);
            return work.run(queries);
        });
    }

    private <T> T withConnection(String operation, boolean transactional, Work<T> work) {
        try (var connection = pool.getConnection()) {
            if (transactional) {
                connection.setAutoCommit(false);
            }
            try {
                T result = work.run(new MariaDbQueries(connection, queryTimeoutSeconds));
                if (transactional) {
                    connection.commit();
                }
                return result;
            } catch (SQLException | RuntimeException failure) {
                if (transactional) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackError) {
                        failure.addSuppressed(rollbackError);
                    }
                }
                throw failure;
            }
        } catch (SQLException error) {
            // Driver messages may include account details. SQL state and code remain safe to report.
            throw new SqlOperationFailure(operation, error);
        }
    }

    static final class SqlOperationFailure extends IllegalStateException {
        final boolean retryable;

        SqlOperationFailure(String operation, SQLException error) {
            super("MariaDB could not " + operation + " (SQL state " + error.getSQLState()
                    + ", code " + error.getErrorCode() + ")");
            String state = error.getSQLState();
            retryable = error instanceof java.sql.SQLTransientException || error instanceof java.sql.SQLRecoverableException
                    || (state != null && (state.startsWith("08") || state.startsWith("40")))
                    || error.getErrorCode() == 1205 || error.getErrorCode() == 1213;
        }
    }

    @Override
    public void close() {
        try {
            queue.close();
        } finally {
            if (writerLease != null) {
                // Closing the physical pool below releases the session's advisory lock.
                try {
                    writerLease.close();
                } catch (SQLException ignored) {
                    // The pool still needs to be closed if the connection was lost.
                }
            }
            pool.close();
        }
    }

    @FunctionalInterface
    interface Work<T> {
        T run(MariaDbQueries queries) throws SQLException;
    }
}
