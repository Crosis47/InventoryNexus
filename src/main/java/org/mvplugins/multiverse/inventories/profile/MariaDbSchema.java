package org.mvplugins.multiverse.inventories.profile;

import java.sql.SQLException;
import java.util.List;

/** Creates an empty schema and upgrades a verified installation. */
final class MariaDbSchema {

    static final int VERSION = 2;

    final String profiles;
    final String globals;
    final String names;
    private final String versions;
    private final String prefix;

    MariaDbSchema(MariaDbStorageSettings settings) {
        prefix = settings.tablePrefix();
        profiles = prefix + "profiles";
        globals = prefix + "global_profiles";
        names = prefix + "player_names";
        versions = prefix + "schema_version";
    }

    void initialize(MariaDbQueries queries) throws SQLException {
        var locked = queries.read("SELECT GET_LOCK(SHA2(CONCAT(DATABASE(), '/', ?), 256), ?)",
                result -> result.getInt(1) == 1, prefix, Math.max(0, queries.timeoutSeconds() - 1));
        if (!locked.getFirst()) {
            throw new IllegalStateException("Another operation holds the InventoryNexus schema lock");
        }
        try {
            initializeWithLock(queries);
        } finally {
            queries.read("SELECT RELEASE_LOCK(SHA2(CONCAT(DATABASE(), '/', ?), 256))",
                    result -> result.getInt(1), prefix);
        }
    }

    private void initializeWithLock(MariaDbQueries queries) throws SQLException {
        if (version(queries) == -1) {
            if (!queries.read("""
                    SELECT TABLE_NAME FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN (?, ?, ?)
                    """, result -> result.getString(1), profiles, globals, names).isEmpty()) {
                throw new IllegalStateException("Found InventoryNexus tables without a schema version");
            }
            queries.execute("""
                    CREATE TABLE IF NOT EXISTS %s (
                        singleton TINYINT NOT NULL PRIMARY KEY CHECK (singleton = 1), version INT NOT NULL
                    ) ENGINE=InnoDB
                    """.formatted(versions));
            // MariaDB commits DDL independently. Version 0 permits an explicit retry after interrupted creation.
            queries.execute("INSERT INTO " + versions + " (singleton, version) VALUES (1, 0)");
        }
        if (version(queries) == 0) {
            createTables(queries);
            // A previous process may have stopped after creating the old table at version 0.
            if (!hasReloadColumn(queries)) {
                addReloadColumn(queries);
            }
            verifyTables(queries);
            queries.execute("UPDATE " + versions + " SET version = ? WHERE singleton = 1 AND version = 0", VERSION);
        }
        verify(queries);
    }

    void upgradeVersionOne(MariaDbQueries queries, String database) throws SQLException {
        // Check the version-row write privilege before the independently committed DDL.
        try {
            queries.execute("UPDATE " + versions + " SET version = version WHERE singleton = 1 AND 1 = 0");
        } catch (SQLException error) {
            throw permissionHint(error, "UPDATE", database, versions);
        }
        if (!hasReloadColumn(queries)) {
            try {
                addReloadColumn(queries);
            } catch (SQLException error) {
                throw permissionHint(error, "ALTER", database, globals);
            }
        }
        verifyTables(queries);
        queries.execute("UPDATE " + versions + " SET version = ? WHERE singleton = 1 AND version = 1", VERSION);
        verify(queries);
    }

    private void addReloadColumn(MariaDbQueries queries) throws SQLException {
        queries.execute("ALTER TABLE " + globals + " ADD COLUMN IF NOT EXISTS inventory_reloads LONGTEXT NOT NULL DEFAULT ''");
    }

    private boolean hasReloadColumn(MariaDbQueries queries) throws SQLException {
        return !queries.read("""
                SELECT COLUMN_NAME FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = 'inventory_reloads'
                """, row -> row.getString(1), globals).isEmpty();
    }

    private static SQLException permissionHint(SQLException error, String privilege, String database, String table) {
        if (error.getErrorCode() == 1142 || error.getErrorCode() == 1143 || error.getErrorCode() == 1044) {
            throw new IllegalStateException("Ask your hosting provider to grant " + privilege + " on "
                    + MariaDbBackup.quote(database) + "." + MariaDbBackup.quote(table)
                    + " to the MariaDB account configured for InventoryNexus, then restart the server.");
        }
        return error;
    }

    void verify(MariaDbQueries queries) throws SQLException {
        int version = version(queries);
        if (version != VERSION) {
            throw new IllegalStateException(version <= 0
                    ? "The InventoryNexus MariaDB schema has not been initialized"
                    : version == 1 ? "InventoryNexus schema 1 requires its matching installation marker for automatic upgrade"
                    : "Unsupported InventoryNexus MariaDB schema version " + version);
        }
        verifyTables(queries);
    }

    int version(MariaDbQueries queries) throws SQLException {
        try {
            return queries.read("SELECT version FROM " + versions + " WHERE singleton = 1",
                    result -> result.getInt(1)).stream().findFirst().orElse(-1);
        } catch (SQLException error) {
            if ("42S02".equals(error.getSQLState())) {
                return -1;
            }
            throw error;
        }
    }

    List<String> tables() {
        return List.of(versions, profiles, globals, names);
    }

    private void verifyTables(MariaDbQueries queries) throws SQLException {
        var tables = queries.read("""
                SELECT ENGINE FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN (?, ?, ?, ?)
                """, result -> "InnoDB".equalsIgnoreCase(result.getString(1)), versions, profiles, globals, names);
        if (tables.size() != 4 || tables.contains(Boolean.FALSE)) {
            throw new IllegalStateException("InventoryNexus requires four InnoDB schema tables");
        }
        queries.read("SELECT player_uuid, scope_type, scope_name, profile_type, payload FROM " + profiles + " LIMIT 0",
                result -> Boolean.TRUE);
        queries.read("SELECT player_uuid, last_known_name, last_world, load_on_login, inventory_reloads FROM " + globals + " LIMIT 0",
                result -> Boolean.TRUE);
        queries.read("SELECT player_uuid, player_name, normalized_name FROM " + names + " LIMIT 0",
                result -> Boolean.TRUE);
    }

    private void createTables(MariaDbQueries queries) throws SQLException {
        queries.execute("""
                CREATE TABLE IF NOT EXISTS %s (
                    player_uuid CHAR(36) CHARACTER SET ascii NOT NULL,
                    scope_type VARCHAR(16) CHARACTER SET ascii NOT NULL,
                    scope_name VARCHAR(255) NOT NULL,
                    profile_type VARCHAR(64) NOT NULL,
                    payload LONGTEXT NOT NULL,
                    PRIMARY KEY (player_uuid, scope_type, scope_name, profile_type),
                    INDEX scope_players (scope_type, scope_name, player_uuid)
                ) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin
                """.formatted(profiles));
        queries.execute("""
                CREATE TABLE IF NOT EXISTS %s (
                    player_uuid CHAR(36) CHARACTER SET ascii NOT NULL PRIMARY KEY,
                    last_known_name VARCHAR(128) NOT NULL,
                    last_world VARCHAR(255) NOT NULL,
                    load_on_login BOOLEAN NOT NULL,
                    inventory_reloads LONGTEXT NOT NULL DEFAULT ''
                ) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin
                """.formatted(globals));
        queries.execute("""
                CREATE TABLE IF NOT EXISTS %s (
                    player_uuid CHAR(36) CHARACTER SET ascii NOT NULL PRIMARY KEY,
                    player_name VARCHAR(128) NOT NULL,
                    normalized_name VARCHAR(128) NOT NULL UNIQUE
                ) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_nopad_bin
                """.formatted(names));
    }
}
