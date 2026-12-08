package org.mvplugins.multiverse.inventories.profile;

import org.bukkit.configuration.file.FileConfiguration;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.history.HistorySettings;
import org.mvplugins.multiverse.inventories.history.HistoryStore;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Locale;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class StorageRuntime implements AutoCloseable {

    private static final String ACTIVE_MARKER = "mariadb-active.id";
    private static final String JSON_JOURNAL = "json-journal";

    private final FlatFileProfileStorage json;
    private final MariaDbLiveStorage mariaDb;
    private final URLClassLoader driver;
    private final HistoryStore history;

    private StorageRuntime(FlatFileProfileStorage json, MariaDbLiveStorage mariaDb, URLClassLoader driver, HistoryStore history) {
        this.json = json;
        this.mariaDb = mariaDb;
        this.driver = driver;
        this.history = history;
    }

    public static boolean requiresProfileProtection(MultiverseInventories plugin, FileConfiguration config) {
        if (config != null && requiresConfiguredProtection(config)) {
            return true;
        }
        Path directory = plugin.getDataFolder().toPath();
        return List.of(ACTIVE_MARKER, "mariadb-setup.id", "mariadb-journal", JSON_JOURNAL, InventoriesConfig.CONFIG_FILENAME,
                        "groups.yml", "playernames.json", "worlds", "groups", "players").stream()
                .anyMatch(name -> !Files.notExists(directory.resolve(name)));
    }

    public static boolean requiresConfiguredProtection(FileConfiguration config) {
        return !"json".equalsIgnoreCase(config.getString("storage.type", "json").trim())
                || config.getBoolean("history.enabled", false);
    }

    public static StorageRuntime start(MultiverseInventories plugin, FileConfiguration config) {
        String backend = configuredBackend(config);
        var historySettings = HistorySettings.read(config);
        var locator = plugin.getServiceLocator();
        var flat = locator.getService(FlatFileProfileStorage.class);
        Path directory = plugin.getDataFolder().toPath();
        if (backend.equals("json")) {
            if (historySettings.enabled()) {
                throw new IllegalStateException("Inventory history requires the MariaDB storage backend");
            }
            if (Files.exists(directory.resolve(ACTIVE_MARKER))) {
                throw new IllegalStateException("This folder has switched to MariaDB. Restore a coordinated backup before returning to JSON.");
            }
            CompletableFuture.runAsync(() -> flat.openJournal(directory.resolve(JSON_JOURNAL), plugin.getLogger())).join();
            locator.bindInstance(ProfileStorage.class, flat);
            return new StorageRuntime(flat, null, null, null);
        }
        var settings = settings(config);
        String setup = configuredSetup(config);
        var runtime = CompletableFuture.supplyAsync(() -> openMariaDb(plugin, flat, directory, settings, setup, historySettings)).join();
        try {
            locator.bindInstance(ProfileStorage.class, runtime.mariaDb);
            return runtime;
        } catch (RuntimeException error) {
            runtime.close();
            throw error;
        }
    }

    public static void validateConfiguration(FileConfiguration config) {
        String backend = configuredBackend(config);
        var history = HistorySettings.read(config);
        if (history.enabled() && !backend.equals("mariadb")) {
            throw new IllegalArgumentException("config.yml history.enabled requires storage.type: mariadb");
        }
        configuredSetup(config);
        if (backend.equals("mariadb")) {
            settings(config);
        }
    }

    private static String configuredBackend(FileConfiguration config) {
        String backend = config.getString("storage.type", "json").trim().toLowerCase(Locale.ROOT);
        if (!backend.equals("json") && !backend.equals("mariadb")) {
            throw new IllegalArgumentException("config.yml storage.type must be json or mariadb");
        }
        return backend;
    }

    private static String configuredSetup(FileConfiguration config) {
        String setup = config.getString("storage.mariadb.setup", "open").trim().toLowerCase(Locale.ROOT);
        if (!setup.equals("open") && !setup.equals("initialize") && !setup.equals("import-json")) {
            throw new IllegalArgumentException("config.yml storage.mariadb.setup must be open, initialize, or import-json");
        }
        return setup;
    }

    private static StorageRuntime openMariaDb(MultiverseInventories plugin, FlatFileProfileStorage flat, Path directory,
                                              MariaDbStorageSettings settings, String setup, HistorySettings historySettings) {
        URLClassLoader driver = null;
        MariaDbProfileStorage database = null;
        MariaDbLiveStorage live = null;
        MariaDbInventoryHistory history = null;
        var thread = Thread.currentThread();
        var previousLoader = thread.getContextClassLoader();
        try {
            Path active = directory.resolve(ACTIVE_MARKER);
            Path pending = directory.resolve("mariadb-setup.id");
            boolean activated = Files.isRegularFile(active);
            boolean initialize = !activated && !setup.equals("open");
            if (!activated && !initialize) {
                throw new IllegalStateException("MariaDB requires an explicit setup. Use initialize for a fresh server or import-json for existing data.");
            }
            DatabaseState source = null;
            if (initialize) {
                Path jsonJournal = directory.resolve(JSON_JOURNAL);
                if (!Files.notExists(jsonJournal)) {
                    flat.openJournal(jsonJournal, plugin.getLogger());
                }
                source = flat.exportForMariaDb();
                if (setup.equals("initialize") && (!source.profiles().isEmpty() || !source.globals().isEmpty() || !source.names().isEmpty())) {
                    throw new IllegalStateException("Existing JSON data requires storage.mariadb.setup: import-json");
                }
            }
            UUID installation = activated ? readId(active) : loadOrCreateId(pending);
            driver = MariaDbDriver.load(directory.resolve("lib"));
            thread.setContextClassLoader(driver);
            database = (initialize || (activated && setup.equals("initialize"))
                    ? MariaDbProfileStorage.initialize(settings) : MariaDbProfileStorage.open(settings)).join();
            database.acquireWriterLease().join();
            database.verifyInstallation(installation, source).join();
            if (historySettings.enabled()) {
                history = new MariaDbInventoryHistory(database, settings.tablePrefix());
                history.initialize().join();
            }
            var journal = new DatabaseJournal(directory.resolve("mariadb-journal").resolve(installation.toString()));
            live = new MariaDbLiveStorage(database, journal, settings.queueCapacity(), plugin.getLogger());
            if (!activated) {
                Files.move(pending, active, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            if (source != null) {
                plugin.getLogger().info("Verified MariaDB cutover with " + source.profiles().size() + " profile records, "
                        + source.globals().size() + " global records, and " + source.names().size() + " indexed names.");
            }
            return new StorageRuntime(null, live, driver, history);
        } catch (IOException | RuntimeException | LinkageError error) {
            try {
                if (history != null) {
                    history.close();
                }
            } catch (RuntimeException closeError) {
                error.addSuppressed(closeError);
            }
            try {
                if (live != null) {
                    live.close();
                } else if (database != null) {
                    database.close();
                }
            } catch (RuntimeException closeError) {
                error.addSuppressed(closeError);
            } finally {
                if (driver != null) {
                    try {
                        driver.close();
                    } catch (IOException closeError) {
                        error.addSuppressed(closeError);
                    }
                }
            }
            throw new IllegalStateException("Could not activate InventoryNexus MariaDB storage", error);
        } finally {
            thread.setContextClassLoader(previousLoader);
        }
    }

    private static UUID loadOrCreateId(Path pending) throws IOException {
        if (Files.isRegularFile(pending)) {
            return readId(pending);
        }
        UUID id = UUID.randomUUID();
        Files.writeString(pending, id.toString(), StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC);
        return id;
    }

    private static UUID readId(Path path) throws IOException {
        return UUID.fromString(Files.readString(path).trim());
    }

    private static MariaDbStorageSettings settings(FileConfiguration config) {
        String root = "storage.mariadb.";
        String password = config.getString(root + "password", "");
        if (password.matches("\\$\\{[A-Za-z_][A-Za-z0-9_]*}")) {
            String variable = password.substring(2, password.length() - 1);
            password = System.getenv(variable);
            if (password == null) {
                throw new IllegalArgumentException("The MariaDB password environment variable is unset: " + variable);
            }
        }
        int pool = config.getInt(root + "pool-size", 4);
        if (pool < 2) {
            throw new IllegalArgumentException("MariaDB pool-size must be at least 2 for a writer lease and profile operations");
        }
        return new MariaDbStorageSettings(config.getString(root + "host", "localhost"), config.getInt(root + "port", 3306),
                config.getString(root + "database", "inventorynexus"), config.getString(root + "username", "inventorynexus"),
                password, config.getString(root + "table-prefix", "in_"), config.getBoolean(root + "verify-tls", true),
                pool, 0, config.getInt(root + "connection-timeout-ms", 5000), config.getInt(root + "query-timeout-seconds", 5),
                config.getInt(root + "queue-capacity", 256), Duration.ofSeconds(30));
    }

    public boolean usesMariaDb() {
        return mariaDb != null;
    }

    /** Internal profile handoff used by the sharing handlers. */
    public CompletableFuture<Void> saveOutgoingProfiles(ProfileDataSource source, List<PlayerProfile> snapshots) {
        return ((CachedProfileDataSource) source).saveOutgoingProfiles(snapshots);
    }

    public Optional<HistoryStore> history() {
        return Optional.ofNullable(history);
    }

    public void checkHealthy() {
        if (mariaDb != null) {
            mariaDb.checkHealthy();
        } else {
            json.checkJournalCapacity();
        }
    }

    public void checkLogin(UUID player) {
        if (mariaDb != null) {
            mariaDb.checkLogin(player);
        }
    }

    public String status() {
        return mariaDb == null ? "JSON | pending writes " + json.pendingPublications() : mariaDb.status();
    }

    @Override
    public void close() {
        if (mariaDb != null) {
            try {
                try {
                    if (history != null) {
                        history.close();
                    }
                } finally {
                    mariaDb.close();
                }
            } finally {
                try {
                    driver.close();
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }
        }
    }
}
