package org.mvplugins.multiverse.inventories.profile;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.time.Duration;
import java.util.Objects;

record MariaDbStorageSettings(String host, int port, String database, String username, String password,
                              String tablePrefix, boolean verifyTls, int poolSize, int minimumIdle,
                              int connectionTimeoutMs, int queryTimeoutSeconds, int queueCapacity,
                              Duration drainTimeout) {

    MariaDbStorageSettings {
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(password, "password");
        Objects.requireNonNull(drainTimeout, "drainTimeout");
        if (!host.matches("[A-Za-z0-9.-]+|\\[[A-Fa-f0-9:]+]")) {
            throw new IllegalArgumentException("Invalid MariaDB host");
        }
        if (port < 1 || port > 65535 || !database.matches("[A-Za-z0-9_][A-Za-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("Invalid MariaDB port or database name");
        }
        if (!tablePrefix.isEmpty() && !tablePrefix.matches("[A-Za-z_][A-Za-z0-9_]{0,31}")) {
            throw new IllegalArgumentException("Invalid MariaDB table prefix");
        }
        if (poolSize < 1 || minimumIdle < 0 || minimumIdle > poolSize || queueCapacity < poolSize) {
            throw new IllegalArgumentException("Invalid MariaDB pool or queue size");
        }
        if (connectionTimeoutMs < 250 || queryTimeoutSeconds < 1 || queryTimeoutSeconds > 300
                || drainTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("Invalid MariaDB timeout");
        }
    }

    HikariDataSource openPool() {
        var config = new HikariConfig();
        config.setPoolName("InventoryNexus-MariaDB");
        config.setDriverClassName("org.mariadb.jdbc.Driver");
        config.setJdbcUrl("jdbc:mariadb://" + host + ":" + port + "/" + database);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(minimumIdle);
        config.setInitializationFailTimeout(-1);
        config.setConnectionTimeout(connectionTimeoutMs);
        config.setValidationTimeout(Math.min(connectionTimeoutMs, 1000));
        config.setConnectionInitSql("SET SESSION sql_mode = CONCAT_WS(',', NULLIF(@@sql_mode, ''), 'STRICT_ALL_TABLES')");
        config.addDataSourceProperty("sslMode", verifyTls ? "verify-full" : "disable");
        config.addDataSourceProperty("connectTimeout", connectionTimeoutMs);
        config.addDataSourceProperty("socketTimeout", (queryTimeoutSeconds + 1) * 1000);
        return new HikariDataSource(config);
    }

    @Override
    public String toString() {
        return "MariaDB storage settings for table prefix " + tablePrefix;
    }
}
