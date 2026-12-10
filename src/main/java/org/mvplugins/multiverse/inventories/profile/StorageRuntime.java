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
import java.nio.file.StandardCopyOption;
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
    private static final String RESET_REQUEST = "mariadb-seasonal-reset.pending";
    private static final String RESET_GENERATION = "mariadb-seasonal-generation.id";
    private static final String CLEAR_ADVANCEMENTS = "clear-advancements";

    private record SeasonalResetRequest(UUID installation, UUID generation, boolean clearAdvancements) {}

    private final FlatFileProfileStorage json;
    private final MariaDbLiveStorage mariaDb;
    private final URLClassLoader driver;
    private final HistoryStore history;
    private final Path directory;
    private final UUID resetGeneration;

    private StorageRuntime(FlatFileProfileStorage json, MariaDbLiveStorage mariaDb, URLClassLoader driver,
                           HistoryStore history, Path directory, UUID resetGeneration) {
        this.json = json;
        this.mariaDb = mariaDb;
        this.driver = driver;
        this.history = history;
        this.directory = directory;
        this.resetGeneration = resetGeneration;
    }

    public static boolean requiresProfileProtection(MultiverseInventories plugin, FileConfiguration config) {
        if (config != null && requiresConfiguredProtection(config)) {
            return true;
        }
        Path directory = plugin.getDataFolder().toPath();
        return List.of(ACTIVE_MARKER, "mariadb-setup.id", "mariadb-journal", RESET_REQUEST, RESET_GENERATION, JSON_JOURNAL, InventoriesConfig.CONFIG_FILENAME,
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
            if (!Files.notExists(directory.resolve(ACTIVE_MARKER))
                    || !Files.notExists(directory.resolve(RESET_REQUEST))
                    || !Files.notExists(directory.resolve(RESET_GENERATION))) {
                throw new IllegalStateException("This folder has switched to MariaDB. Restore a coordinated backup before returning to JSON.");
            }
            CompletableFuture.runAsync(() -> flat.openJournal(directory.resolve(JSON_JOURNAL), plugin.getLogger())).join();
            locator.bindInstance(ProfileStorage.class, flat);
            return new StorageRuntime(flat, null, null, null, directory, null);
        }
        var settings = settings(config);
        boolean resetting = !Files.notExists(directory.resolve(RESET_REQUEST));
        if (resetting && !plugin.getServer().getOnlinePlayers().isEmpty()) {
            throw new IllegalStateException("A seasonal database reset requires a full restart with all players disconnected.");
        }
        var request = resetting ? readSeasonalRequest(directory) : null;
        var runtime = CompletableFuture.supplyAsync(() -> openMariaDb(plugin, flat, directory, settings, historySettings,
                request)).join();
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

    private static StorageRuntime openMariaDb(MultiverseInventories plugin, FlatFileProfileStorage flat, Path directory,
                                              MariaDbStorageSettings settings, HistorySettings historySettings,
                                              SeasonalResetRequest request) {
        URLClassLoader driver = null;
        MariaDbProfileStorage database = null;
        MariaDbLiveStorage live = null;
        MariaDbInventoryHistory history = null;
        var thread = Thread.currentThread();
        var previousLoader = thread.getContextClassLoader();
        try {
            Path active = directory.resolve(ACTIVE_MARKER);
            Path pending = directory.resolve("mariadb-setup.id");
            boolean activated = !Files.notExists(active);
            Path resetRequest = directory.resolve(RESET_REQUEST);
            Path generationFile = directory.resolve(RESET_GENERATION);
            if (!activated && (!Files.notExists(resetRequest) || !Files.notExists(generationFile))) {
                throw new IllegalStateException("The MariaDB installation marker is required to recover a seasonal reset");
            }
            if (!activated && Files.notExists(pending) && !Files.notExists(directory.resolve("mariadb-journal"))) {
                throw new IllegalStateException("An InventoryNexus MariaDB journal exists without its installation marker");
            }
            DatabaseState source = null;
            if (!activated) {
                Path jsonJournal = directory.resolve(JSON_JOURNAL);
                if (!Files.notExists(jsonJournal)) {
                    flat.openJournal(jsonJournal, plugin.getLogger());
                }
                source = flat.exportForMariaDb();
            }
            UUID installation = activated ? readId(active) : loadOrCreateId(pending);
            if (request != null && !request.installation().equals(installation)) {
                throw new IOException("The seasonal reset marker does not match the MariaDB installation");
            }
            driver = MariaDbDriver.load(directory.resolve("lib"));
            thread.setContextClassLoader(driver);
            database = MariaDbProfileStorage.openForStartup(settings).join();
            database.acquireWriterLease().join();
            UUID generation = readSeasonalId(generationFile, installation);
            Path advancementRoot = request != null && request.clearAdvancements()
                    && !request.generation().equals(generation)
                    ? SeasonalAdvancements.worldRoot(plugin.getServer()) : null;
            var journal = new DatabaseJournal(journalDirectory(directory, installation, generation));
            var backups = directory.resolve("mariadb-backups");
            java.util.function.Consumer<Path> backupSaved = path ->
                    plugin.getLogger().info("Verified InventoryNexus MariaDB backup at " + path);
            if (activated) {
                database.openInstallation(installation, backups, journal, backupSaved).join();
            } else {
                database.initializeForStartup().join();
                database.verifyInstallation(installation, source).join();
            }
            if (request != null) {
                UUID requested = request.generation();
                if (!requested.equals(generation)) {
                    // The verified ZIP and writer lease are in place when this runs, before any reset DELETE.
                    database.resetInstallation(installation, requested, backups, journal, backupSaved.andThen(path -> {
                        if (advancementRoot != null) {
                            try {
                                SeasonalAdvancements.archive(advancementRoot, requested, archived ->
                                        plugin.getLogger().info("Archived pre-season player advancements at " + archived));
                            } catch (IOException error) {
                                throw new UncheckedIOException("Clear Advancements could not archive player progress under "
                                        + advancementRoot + ". The reset is still pending. Check the reported path "
                                        + "and permissions, keep the archives in place, then restart with players disconnected.", error);
                            }
                        }
                    })).join();
                    writeSeasonalMarker(generationFile, installation, requested, false);
                    plugin.getLogger().info("Published InventoryNexus seasonal generation " + requested);
                    generation = requested;
                    journal = new DatabaseJournal(journalDirectory(directory, installation, generation));
                }
                Files.delete(resetRequest);
                plugin.getLogger().info("InventoryNexus seasonal reset completed");
            }
            if (historySettings.enabled()) {
                history = new MariaDbInventoryHistory(database, settings.tablePrefix());
                history.initialize().join();
            }
            live = new MariaDbLiveStorage(database, journal, settings.queueCapacity(), plugin.getLogger());
            if (!activated) {
                Files.move(pending, active, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            }
            if (source != null) {
                plugin.getLogger().info("Verified MariaDB cutover with " + source.profiles().size() + " profile records, "
                        + source.globals().size() + " global records, and " + source.names().size() + " indexed names.");
            }
            return new StorageRuntime(null, live, driver, history, directory, generation);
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

    private static Path journalDirectory(Path directory, UUID installation, UUID generation) {
        var root = directory.resolve("mariadb-journal").resolve(installation.toString());
        return generation == null ? root : root.resolve(generation.toString());
    }

    private static UUID readSeasonalId(Path path, UUID installation) throws IOException {
        if (Files.notExists(path)) {
            return null;
        }
        var values = Files.readAllLines(path);
        if (values.size() != 2 || !installation.toString().equals(values.getFirst())) {
            throw new IOException("The seasonal reset marker does not match the MariaDB installation");
        }
        return UUID.fromString(values.get(1));
    }

    private static SeasonalResetRequest readSeasonalRequest(Path directory) {
        try {
            var values = Files.readAllLines(directory.resolve(RESET_REQUEST));
            boolean clearAdvancements = values.size() == 3 && values.get(2).equals(CLEAR_ADVANCEMENTS);
            if (values.size() != 2 && !clearAdvancements) {
                throw new IOException("The seasonal reset request has an invalid format");
            }
            return new SeasonalResetRequest(UUID.fromString(values.getFirst()), UUID.fromString(values.get(1)),
                    clearAdvancements);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not read the InventoryNexus seasonal reset request", error);
        }
    }

    private static void writeSeasonalMarker(Path path, UUID installation, UUID generation, boolean clearAdvancements)
            throws IOException {
        var temp = Files.createTempFile(path.getParent(), "seasonal-", ".tmp");
        try {
            String options = clearAdvancements ? CLEAR_ADVANCEMENTS + "\n" : "";
            Files.writeString(temp, installation + "\n" + generation + "\n" + options, StandardOpenOption.SYNC);
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public void scheduleSeasonalReset() throws IOException {
        scheduleSeasonalReset(false);
    }

    public void scheduleSeasonalReset(boolean clearAdvancements) throws IOException {
        if (!usesMariaDb()) {
            throw new IllegalStateException("Seasonal database reset requires active MariaDB storage.");
        }
        var request = directory.resolve(RESET_REQUEST);
        if (!Files.notExists(request)) {
            throw new IllegalStateException("A seasonal database reset is already scheduled for the next restart.");
        }
        writeSeasonalMarker(request, readId(directory.resolve(ACTIVE_MARKER)), UUID.randomUUID(), clearAdvancements);
    }

    public Optional<UUID> resetGeneration() {
        return Optional.ofNullable(resetGeneration);
    }

    public boolean isSeasonalResetScheduled() {
        return Files.isRegularFile(directory.resolve(RESET_REQUEST));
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
        if (mariaDb == null) {
            return "JSON | pending writes " + json.pendingPublications();
        }
        return mariaDb.status() + (isSeasonalResetScheduled() ? " | seasonal reset scheduled" : "");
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
