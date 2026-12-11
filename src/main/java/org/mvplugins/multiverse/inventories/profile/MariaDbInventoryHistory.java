package org.mvplugins.multiverse.inventories.profile;

import org.mvplugins.multiverse.inventories.history.HistoryStore;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class MariaDbInventoryHistory implements HistoryStore {

    private static final int SCHEMA_VERSION = 1;
    static final int CLEANUP_BATCH = 128;
    private static final String ENTRY_COLUMNS = "s.id, s.player_uuid, s.player_name, s.world_name, s.game_mode, "
            + "s.owners, s.captured_ms, s.trigger_name, s.occupied_slots";

    private final MariaDbProfileStorage database;
    private final OrderedDatabaseExecutor queue = new OrderedDatabaseExecutor(1, 128, Duration.ofSeconds(10));
    private final String versions;
    private final String snapshots;
    private final String payloads;

    MariaDbInventoryHistory(MariaDbProfileStorage database, String prefix) {
        this.database = database;
        versions = prefix + "history_version";
        snapshots = prefix + "history_snapshots";
        payloads = prefix + "history_payloads";
    }

    CompletableFuture<Void> initialize() {
        return submit("initialize inventory history", false, queries -> {
            var version = readVersion(queries);
            if (!version.isEmpty() && version.getFirst() != SCHEMA_VERSION) {
                throw new IllegalStateException("Unsupported inventory history schema version " + version.getFirst());
            }
            if (version.isEmpty()) {
                queries.execute("""
                        CREATE TABLE IF NOT EXISTS %s (
                            singleton TINYINT NOT NULL PRIMARY KEY CHECK (singleton = 1), version INT NOT NULL
                        ) ENGINE=InnoDB
                        """.formatted(versions));
                createTables(queries);
            }
            verifyTables(queries);
            if (version.isEmpty()) {
                queries.execute("INSERT INTO " + versions + " (singleton, version) VALUES (1, ?)", SCHEMA_VERSION);
            }
            return null;
        });
    }

    private List<Integer> readVersion(MariaDbQueries queries) throws SQLException {
        try {
            return queries.read("SELECT version FROM " + versions + " WHERE singleton = 1", row -> row.getInt(1));
        } catch (SQLException error) {
            if ("42S02".equals(error.getSQLState())) {
                return List.of();
            }
            throw error;
        }
    }

    private void createTables(MariaDbQueries queries) throws SQLException {
        queries.execute("""
                CREATE TABLE IF NOT EXISTS %s (
                    payload_hash CHAR(64) CHARACTER SET ascii NOT NULL PRIMARY KEY,
                    format_version INT NOT NULL,
                    data_version INT NOT NULL,
                    payload LONGBLOB NOT NULL
                ) ENGINE=InnoDB
                """.formatted(payloads));
        queries.execute("""
                CREATE TABLE IF NOT EXISTS %s (
                    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,
                    player_name VARCHAR(128) NOT NULL,
                    world_name VARCHAR(255) NOT NULL,
                    game_mode VARCHAR(16) CHARACTER SET ascii NOT NULL,
                    stream_hash CHAR(64) CHARACTER SET ascii NOT NULL,
                    owners TEXT NOT NULL,
                    captured_ms BIGINT NOT NULL,
                    trigger_name VARCHAR(24) CHARACTER SET ascii NOT NULL,
                    occupied_slots INT NOT NULL,
                    payload_hash CHAR(64) CHARACTER SET ascii NOT NULL,
                    INDEX player_time (player_uuid, captured_ms, id),
                    INDEX player_stream (player_uuid, stream_hash, captured_ms, id),
                    INDEX capture_time (captured_ms, id),
                    FOREIGN KEY (payload_hash) REFERENCES %s (payload_hash)
                ) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin
                """.formatted(snapshots, payloads));
    }

    private void verifyTables(MariaDbQueries queries) throws SQLException {
        var engines = queries.read("""
                SELECT ENGINE FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN (?, ?, ?)
                """, row -> "InnoDB".equalsIgnoreCase(row.getString(1)), versions, snapshots, payloads);
        if (engines.size() != 3 || engines.contains(Boolean.FALSE)) {
            throw new IllegalStateException("Inventory history requires three InnoDB tables");
        }
        queries.read("SELECT " + ENTRY_COLUMNS + ", s.stream_hash, s.payload_hash FROM " + snapshots + " s LIMIT 0", row -> true);
        queries.read("SELECT payload_hash, format_version, data_version, payload FROM " + payloads + " LIMIT 0", row -> true);
    }

    @Override
    public CompletableFuture<OptionalLong> record(Capture capture) {
        return submit("record an inventory snapshot", true, queries -> {
            byte[] bytes = capture.payload();
            String hash = payloadHash(capture.formatVersion(), capture.dataVersion(), bytes);
            String stream = hash(capture.owners().getBytes(StandardCharsets.UTF_8));
            if (capture.trigger() != HistoryTrigger.PRE_RESTORE
                    && latestHash(queries, capture.player(), stream, capture.capturedAt()).filter(hash::equals).isPresent()) {
                return OptionalLong.empty();
            }
            queries.execute("""
                    INSERT INTO %s (payload_hash, format_version, data_version, payload) VALUES (?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE payload_hash = VALUES(payload_hash)
                    """.formatted(payloads), hash, capture.formatVersion(), capture.dataVersion(), bytes);
            queries.execute("""
                    INSERT INTO %s (player_uuid, player_name, world_name, game_mode, stream_hash, owners,
                        captured_ms, trigger_name, occupied_slots, payload_hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.formatted(snapshots), capture.player().toString(), capture.name(), capture.world(), capture.mode(), stream,
                    capture.owners(), capture.capturedAt().toEpochMilli(), capture.trigger().name(), capture.occupiedSlots(), hash);
            return OptionalLong.of(queries.read("SELECT LAST_INSERT_ID()", row -> row.getLong(1)).getFirst());
        });
    }

    private Optional<String> latestHash(MariaDbQueries queries, UUID player, String stream, Instant captureTime) throws SQLException {
        return queries.read("""
                SELECT payload_hash FROM %s WHERE player_uuid = ? AND stream_hash = ?
                    AND captured_ms <= ? AND game_mode <> 'SPECTATOR'
                ORDER BY captured_ms DESC, id DESC LIMIT 1
                """.formatted(snapshots), row -> row.getString(1), player.toString(), stream, captureTime.toEpochMilli())
                .stream().findFirst();
    }

    @Override
    public CompletableFuture<List<Entry>> list(UUID player, int limit, long offset) {
        return listEntries("", List.of(player.toString()), limit, offset);
    }

    @Override
    public CompletableFuture<List<PlayerEntry>> listPlayers(int limit, long offset) {
        return submit("list players with inventory history", false, queries -> queries.read("""
                SELECT players.player_uuid, s.player_name
                FROM (SELECT DISTINCT player_uuid FROM %s) players
                JOIN %s s ON s.id = (
                    SELECT latest.id FROM %s latest FORCE INDEX (player_time)
                    WHERE latest.player_uuid = players.player_uuid AND latest.game_mode <> 'SPECTATOR'
                    ORDER BY latest.captured_ms DESC, latest.id DESC LIMIT 1
                )
                ORDER BY LOWER(s.player_name), players.player_uuid LIMIT ? OFFSET ?
                """.formatted(snapshots, snapshots, snapshots),
                row -> new PlayerEntry(UUID.fromString(row.getString(1)), row.getString(2)), pageLimit(limit), Math.max(0, offset)));
    }

    @Override
    public CompletableFuture<List<Layout>> listLayouts(UUID player) {
        return submit("list inventory history profile layouts", false, queries -> queries.read("""
                SELECT s.stream_hash, s.owners
                FROM (SELECT MAX(id) AS id FROM %s WHERE player_uuid = ? AND game_mode <> 'SPECTATOR' GROUP BY stream_hash) layouts
                JOIN %s s ON s.id = layouts.id
                """.formatted(snapshots, snapshots), row -> new Layout(row.getString(1), row.getString(2)), player.toString()));
    }

    @Override
    public CompletableFuture<List<Entry>> listInLayouts(UUID player, Set<String> streams, int limit, long offset) {
        if (streams.isEmpty()) {
            return CompletableFuture.completedFuture(List.of());
        }
        var parameters = new ArrayList<String>();
        parameters.add(player.toString());
        parameters.addAll(streams);
        String filter = " AND s.stream_hash IN (" + String.join(", ", Collections.nCopies(streams.size(), "?")) + ")";
        return listEntries(filter, parameters, limit, offset);
    }

    private CompletableFuture<List<Entry>> listEntries(String filter, List<String> values, int limit, long offset) {
        var parameters = new ArrayList<Object>(values);
        parameters.add(pageLimit(limit));
        parameters.add(Math.max(0, offset));
        // Existing duplicate rows remain addressable by ID. List the first row of each unchanged run.
        return submit("list inventory snapshots", false, queries -> queries.read("""
                SELECT %s FROM (
                    SELECT id FROM (
                        SELECT s.id, s.captured_ms, s.payload_hash, s.trigger_name,
                            LAG(s.payload_hash) OVER (PARTITION BY s.stream_hash ORDER BY s.captured_ms, s.id) AS earlier_hash
                        FROM %s s WHERE s.player_uuid = ? AND s.game_mode <> 'SPECTATOR' %s
                    ) candidates
                    WHERE earlier_hash IS NULL OR payload_hash <> earlier_hash OR trigger_name = 'PRE_RESTORE'
                    ORDER BY captured_ms DESC, id DESC LIMIT ? OFFSET ?
                ) selected JOIN %s s ON s.id = selected.id
                ORDER BY s.captured_ms DESC, s.id DESC
                """.formatted(ENTRY_COLUMNS, snapshots, filter, snapshots),
                MariaDbInventoryHistory::readEntry, parameters.toArray()));
    }

    private static int pageLimit(int limit) {
        return Math.max(1, Math.min(limit, 100));
    }

    @Override
    public CompletableFuture<Optional<Snapshot>> find(long id) {
        return findSnapshot("s.id = ?", id);
    }

    @Override
    public CompletableFuture<Optional<Snapshot>> findAtOrBefore(UUID player, Instant cutoff) {
        return findSnapshot("""
                s.player_uuid = ? AND s.captured_ms <= ? AND s.game_mode <> 'SPECTATOR'
                ORDER BY s.captured_ms DESC, s.id DESC LIMIT 1
                """,
                player.toString(), cutoff.toEpochMilli());
    }

    private CompletableFuture<Optional<Snapshot>> findSnapshot(String selection, Object... parameters) {
        return submit("read an inventory snapshot", false, queries -> queries.read("""
                SELECT %s, p.format_version, p.data_version, p.payload_hash, p.payload
                FROM %s s JOIN %s p ON p.payload_hash = s.payload_hash WHERE %s
                """.formatted(ENTRY_COLUMNS, snapshots, payloads, selection), MariaDbInventoryHistory::readSnapshot,
                parameters).stream().findFirst());
    }

    private static Snapshot readSnapshot(ResultSet row) throws SQLException {
        int format = row.getInt(10);
        int dataVersion = row.getInt(11);
        String expectedHash = row.getString(12);
        byte[] payload = row.getBytes(13);
        if (!expectedHash.equals(payloadHash(format, dataVersion, payload))) {
            throw new IllegalStateException("The stored inventory snapshot failed its content hash check");
        }
        return new Snapshot(readEntry(row), format, dataVersion, expectedHash, payload);
    }

    private static Entry readEntry(ResultSet row) throws SQLException {
        return new Entry(row.getLong(1), UUID.fromString(row.getString(2)), row.getString(3), row.getString(4), row.getString(5),
                row.getString(6), Instant.ofEpochMilli(row.getLong(7)), HistoryTrigger.valueOf(row.getString(8)), row.getInt(9));
    }

    @Override
    public CompletableFuture<Boolean> cleanBefore(Instant cutoff) {
        long timestamp = cutoff.toEpochMilli();
        return submit("prune inventory history", true, queries -> {
            // Leave the last snapshot at or before the retention boundary for each ownership layout.
            var expired = queries.read("""
                    SELECT s.id FROM %s s WHERE s.captured_ms < ? AND EXISTS (
                        SELECT 1 FROM %s newer WHERE newer.player_uuid = s.player_uuid AND newer.stream_hash = s.stream_hash
                        AND (s.game_mode = 'SPECTATOR' OR newer.game_mode <> 'SPECTATOR')
                        AND newer.captured_ms >= s.captured_ms AND newer.captured_ms <= ?
                        AND (newer.captured_ms > s.captured_ms OR newer.id > s.id)
                    ) ORDER BY s.captured_ms, s.id LIMIT ?
                    """.formatted(snapshots, snapshots), row -> row.getLong(1), timestamp, timestamp, CLEANUP_BATCH);
            if (!expired.isEmpty()) {
                queries.batch("DELETE FROM " + snapshots + " WHERE id = ?", expired.stream().map(id -> new Object[]{id}).toList());
            }
            int deleted = queries.execute("""
                    DELETE FROM %s WHERE NOT EXISTS (SELECT 1 FROM %s s WHERE s.payload_hash = %s.payload_hash) LIMIT ?
                    """.formatted(payloads, snapshots, payloads), CLEANUP_BATCH);
            return expired.size() == CLEANUP_BATCH || deleted == CLEANUP_BATCH;
        });
    }

    @Override
    public int pending() {
        return queue.pending();
    }

    private <T> CompletableFuture<T> submit(String operation, boolean transactional, MariaDbProfileStorage.Work<T> work) {
        return queue.submit(List.of(), () -> database.withHistoryConnection(operation, transactional, work));
    }

    private static String hash(byte[]... fields) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (byte[] field : fields) {
                digest.update(field);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static String payloadHash(int format, int dataVersion, byte[] payload) {
        return hash(ByteBuffer.allocate(8).putInt(format).putInt(dataVersion).array(), payload);
    }

    @Override
    public void close() {
        queue.close();
    }
}
