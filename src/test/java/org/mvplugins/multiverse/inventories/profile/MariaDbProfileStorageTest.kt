package org.mvplugins.multiverse.inventories.profile

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockbukkit.mockbukkit.MockBukkit
import org.mvplugins.multiverse.inventories.MultiverseInventories
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.mock.MVServerMock
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult.Status
import org.mvplugins.multiverse.inventories.profile.bulkedit.PlayerProfilesPayload
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey
import org.mvplugins.multiverse.inventories.profile.key.ContainerType.GROUP
import org.mvplugins.multiverse.inventories.profile.key.ContainerType.WORLD
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope
import org.mvplugins.multiverse.inventories.profile.key.ProfileType
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes.CREATIVE
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes.SURVIVAL
import org.mvplugins.multiverse.inventories.share.Sharables
import java.sql.DriverManager
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "INVENTORYNEXUS_TEST_MARIADB_PORT", matches = "[0-9]+")
class MariaDbProfileStorageTest : TestWithMockBukkit() {

    private val settings = MariaDbStorageSettings("127.0.0.1", requireNotNull(System.getenv("INVENTORYNEXUS_TEST_MARIADB_PORT")).toInt(),
        requireNotNull(System.getenv("INVENTORYNEXUS_TEST_MARIADB_DATABASE")),
        requireNotNull(System.getenv("INVENTORYNEXUS_TEST_MARIADB_USERNAME")),
        requireNotNull(System.getenv("INVENTORYNEXUS_TEST_MARIADB_PASSWORD")),
        "in_test_${UUID.randomUUID().toString().take(8)}_", false, 2, 0, 1200, 2, 12, Duration.ofSeconds(8))
    private val first = GlobalProfileKey.of(UUID.randomUUID(), "StorageTest")
    private val second = GlobalProfileKey.of(UUID.randomUUID(), "Destination")

    @Test
    fun `over-capacity bulk edits publish in order and preserve results across restart`() {
        val config = YamlConfiguration.loadConfiguration(multiverseInventories.dataFolder.resolve(InventoriesConfig.CONFIG_FILENAME))
        MockBukkit.unmock()
        server = MockBukkit.mock(MVServerMock())
        multiverseInventories = server.pluginManager.loadPlugin(MultiverseInventories::class.java) as MultiverseInventories
        val root = "storage.mariadb"
        config.set("storage.type", "mariadb")
        config.set("$root.setup", "initialize")
        config.set("$root.host", "127.0.0.1")
        config.set("$root.port", settings.port())
        config.set("$root.database", settings.database())
        config.set("$root.username", settings.username())
        config.set("$root.password", settings.password())
        config.set("$root.table-prefix", settings.tablePrefix())
        config.set("$root.verify-tls", false)
        config.set("$root.pool-size", 2)
        config.set("$root.queue-capacity", 2)
        config.save(multiverseInventories.dataFolder.resolve(InventoriesConfig.CONFIG_FILENAME))
        val library = multiverseInventories.dataFolder.toPath().resolve("lib")
        Files.createDirectories(library)
        val driver = Path.of(Class.forName("org.mariadb.jdbc.Driver").protectionDomain.codeSource.location.toURI())
        Files.copy(driver, library.resolve(driver.fileName))
        server.pluginManager.enablePlugin(multiverseInventories)
        assertTrue(multiverseInventories.storageRuntime.usesMariaDb())
        val locator = multiverseInventories.serviceLocator
        val data = locator.getService(ProfileDataSource::class.java)
        val creator = locator.getService(BulkEditCreator::class.java)
        val players = (1..8).map { GlobalProfileKey.of(UUID.randomUUID(), "Bulk$it") }.toTypedArray()
        val containers = arrayOf(ContainerKey.create(WORLD, "bulk-main"), ContainerKey.create(GROUP, "bulk-group"),
            ContainerKey.create(WORLD, "bulk-other"))
        val payload = PlayerProfilesPayload(players, containers, arrayOf(SURVIVAL), false)
        val seed = data.forBulkEdit()
        for (player in players) {
            for (container in containers) {
                val scope = ProfileScope(container, player)
                for (type in listOf(SURVIVAL, CREATIVE)) {
                    seed.updatePlayerProfile(PlayerProfile.newProfile(scope.forProfileType(type)).apply {
                        set(Sharables.HEALTH, 12.0)
                    }).join()
                }
            }
        }
        sql().use { it.execute("""
            CREATE TRIGGER ${settings.tablePrefix()}slow_delete BEFORE DELETE ON ${settings.tablePrefix()}profiles
            FOR EACH ROW DO SLEEP(0.02)
        """.trimIndent()) }
        // The second batch must clear the global profile after the first batch's login flag writes.
        val cleared = creator.playerProfileClear(payload).execute()
        val globals = creator.globalProfileClear(arrayOf(first, players.last()), true).execute()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!globals.isDone) {
            assertTrue(System.nanoTime() < deadline, "Bulk edit exceeded its test deadline")
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
        assertEquals(24, cleared.join().successCount)
        assertEquals(0, cleared.join().failureCount)
        assertEquals(listOf(Status.STORAGE_FAILED, Status.STORED), globals.join().outcomes.map { it.status() })
        assertEquals(1, globals.join().successCount)
        assertEquals(1, globals.join().failureCount)

        server.pluginManager.disablePlugin(multiverseInventories)
        MariaDbProfileStorage.open(settings).join().use { reopened ->
            for (player in players) {
                for (container in containers) {
                    val scope = ProfileScope(container, player)
                    assertTrue(reopened.readProfile(scope.forProfileType(SURVIVAL)).join().isEmpty)
                    if (player == players.last()) {
                        assertTrue(reopened.readProfile(scope.forProfileType(CREATIVE)).join().isEmpty)
                    } else {
                        assertEquals(12.0, storedHealth(reopened, scope, CREATIVE))
                        assertTrue(reopened.readGlobalProfile(player).join().orElseThrow().shouldLoadOnLogin())
                    }
                }
            }
            assertTrue(reopened.readGlobalProfile(players.last()).join().isEmpty)
        }
    }

    @Test
    fun `transient SQL failure retries in order while local checkpoints remain available`() {
        val scope = ProfileScope.of(WORLD, "retry", first)
        val key = scope.forProfileType(SURVIVAL)
        val journal = DatabaseJournal(multiverseInventories.dataFolder.toPath().resolve("transient-journal"))
        val database = MariaDbProfileStorage.initialize(settings).join()
        database.acquireWriterLease().join()
        val retryStarted = CountDownLatch(1)
        val logger = java.util.logging.Logger.getAnonymousLogger()
        logger.addHandler(object : Handler() {
            override fun publish(record: LogRecord) {
                if (record.message.contains("will retry")) retryStarted.countDown()
            }
            override fun flush() {}
            override fun close() {}
        })
        val trigger = "${settings.tablePrefix()}retry_write"
        sql().use { it.execute("""
            CREATE TRIGGER $trigger BEFORE INSERT ON ${settings.tablePrefix()}profiles
            FOR EACH ROW SIGNAL SQLSTATE '40001' SET MESSAGE_TEXT = 'transient storage test'
        """.trimIndent()) }
        MariaDbLiveStorage(database, journal, 8, logger).use { live ->
            try {
                live.writeProfile(PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 6.0) }).join()
                assertTrue(retryStarted.await(5, TimeUnit.SECONDS))
                live.writeProfile(PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 9.0) }).join()
                assertEquals(9.0, live.readProfile(key).join().orElseThrow().get(Sharables.HEALTH))
                assertEquals(2, journal.entries().size)
            } finally {
                sql().use { it.execute("DROP TRIGGER $trigger") }
            }
        }
        assertTrue(journal.entries().isEmpty())
        MariaDbProfileStorage.open(settings).join().use { reopened ->
            assertEquals(9.0, storedHealth(reopened, scope, SURVIVAL))
        }
    }

    @Test
    fun `multi owner acceptance consumes one slot and restart replays both rows`() {
        val world = ProfileScope.of(WORLD, "batch-world", first).forProfileType(SURVIVAL)
        val group = ProfileScope.of(GROUP, "batch-group", first).forProfileType(SURVIVAL)
        val directory = multiverseInventories.dataFolder.toPath().resolve("batch-journal")
        val journal = DatabaseJournal(directory)
        val database = MariaDbProfileStorage.initialize(settings).join()
        database.acquireWriterLease().join()
        val edits = listOf(world, group).map { key ->
            PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 9.0) }
        }
        MariaDbLiveStorage(database, journal, 1, multiverseInventories.logger).use { live ->
            Files.delete(directory)
            assertFailsWith<CompletionException> { live.writeProfiles(edits).join() }
            assertTrue(live.readProfile(world).join().isEmpty)
            assertTrue(live.readProfile(group).join().isEmpty)
            Files.createDirectory(directory)

            sql().use { it.execute("""
                CREATE TRIGGER ${settings.tablePrefix()}hold_batch BEFORE INSERT ON ${settings.tablePrefix()}profiles
                FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'batch write failure'
            """.trimIndent()) }
            live.writeProfiles(edits).join()
            assertEquals(2, DatabaseJournal.read(journal.entries().single()).profiles().size)
            assertFailsWith<CompletionException> { live.writeProfiles(edits).join() }
            assertEquals(9.0, live.readProfile(world).join().orElseThrow().get(Sharables.HEALTH))
            assertEquals(9.0, live.readProfile(group).join().orElseThrow().get(Sharables.HEALTH))
        }
        sql().use { it.execute("DROP TRIGGER ${settings.tablePrefix()}hold_batch") }
        val reopened = MariaDbProfileStorage.open(settings).join()
        reopened.acquireWriterLease().join()
        MariaDbLiveStorage(reopened, journal, 1, multiverseInventories.logger).use { live ->
            assertTrue(journal.entries().isEmpty())
            assertEquals(9.0, live.readProfile(world).join().orElseThrow().get(Sharables.HEALTH))
            assertEquals(9.0, live.readProfile(group).join().orElseThrow().get(Sharables.HEALTH))
        }
    }

    @Test
    fun `ordinary open rejects an uninitialized or unsupported schema`() {
        val error = assertFailsWith<CompletionException> { MariaDbProfileStorage.open(settings).join() }
        assertTrue(error.cause!!.message!!.contains("has not been initialized"))
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            assertEquals(2, storage.diagnostics().schemaVersion())
        }
        MariaDbProfileStorage.initialize(settings).join().close()
        sql().use { it.execute("UPDATE ${settings.tablePrefix()}schema_version SET version = 99") }

        val newer = assertFailsWith<CompletionException> { MariaDbProfileStorage.open(settings).join() }
        assertTrue(newer.cause!!.message!!.contains("schema version 99"))
        assertFailsWith<CompletionException> { MariaDbProfileStorage.initialize(settings).join() }
    }

    @Test
    fun `inventory journal replays changed slots and scoped reload metadata together after restart`() {
        val world = ProfileScope.of(WORLD, "editor-world", first).forProfileType(SURVIVAL)
        val group = ProfileScope.of(GROUP, "editor-group", first).forProfileType(SURVIVAL)
        val journal = DatabaseJournal(multiverseInventories.dataFolder.toPath().resolve("editor-journal"))
        val item = ItemStack.of(Material.DIAMOND, 5)
        val before = arrayOfNulls<ItemStack>(36).also { it[0] = item }
        val after = arrayOfNulls<ItemStack>(36)
        val patch = listOf(InventoryProfileChange(world, Sharables.INVENTORY, before, after),
            InventoryProfileChange(group, Sharables.OFF_HAND, arrayOfNulls(1), arrayOf(item)))
        val database = MariaDbProfileStorage.initialize(settings).join()
        database.writeProfile(PlayerProfile.newProfile(world).apply {
            set(Sharables.INVENTORY, before)
            set(Sharables.HEALTH, 9.0)
        }).join()
        database.acquireWriterLease().join()
        val trigger = "${settings.tablePrefix()}hold_edit"
        sql().use { it.execute("""
            CREATE TRIGGER $trigger BEFORE INSERT ON ${settings.tablePrefix()}profiles
            FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'editor replay fixture'
        """.trimIndent()) }
        MariaDbLiveStorage(database, journal, 8, multiverseInventories.logger).use { live ->
            live.modifyGlobalProfile(first, { it.addInventoryReloads(patch) }, patch).join()
            val entry = DatabaseJournal.read(journal.entries().single())
            assertEquals(2, entry.profiles().size)
            assertEquals(1, entry.globals().size)
            assertFailsWith<CompletionException> {
                live.modifyGlobalProfile(first, { it.addInventoryReloads(patch) }, patch).join()
            }
        }
        sql().use { it.execute("DROP TRIGGER $trigger") }
        val reopened = MariaDbProfileStorage.open(settings).join()
        reopened.acquireWriterLease().join()
        MariaDbLiveStorage(reopened, journal, 8, multiverseInventories.logger).use { live ->
            assertTrue(journal.entries().isEmpty())
            val saved = live.readProfile(world).join().orElseThrow()
            assertEquals(9.0, saved.get(Sharables.HEALTH))
            assertTrue(saved.get(Sharables.INVENTORY).none { it != null && !it.isEmpty })
            assertEquals(item, live.readProfile(group).join().orElseThrow().get(Sharables.OFF_HAND))
            assertEquals(patch.map { InventoryProfileChange.reloadToken(it.owner(), it.share()) }.toSet(),
                live.readGlobalProfile(first).join().orElseThrow().inventoryReloads())
        }
    }

    @Test
    fun `version one upgrades explicitly and keeps existing global metadata`() {
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            storage.modifyGlobalProfile(first) { it.setLastWorld("original") }.join()
        }
        sql().use {
            it.execute("ALTER TABLE ${settings.tablePrefix()}global_profiles DROP COLUMN inventory_reloads")
            it.execute("UPDATE ${settings.tablePrefix()}schema_version SET version = 1")
        }
        assertFailsWith<CompletionException> { MariaDbProfileStorage.open(settings).join() }
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            val global = storage.readGlobalProfile(first).join().orElseThrow()
            assertEquals("original", global.lastWorld)
            assertTrue(global.inventoryReloads().isEmpty())
        }
    }

    @Test
    fun `UUID scope mode item bytes and locations survive closing and reopening the provider`() {
        val world = server.addSimpleWorld("saved_location")
        val location = Location(world, 1.25, 72.0, -4.5, 90f, 5f)
        serviceLocator.getService(InventoriesConfig::class.java).setUseByteSerializationForInventoryData(true).get()
        val scope = ProfileScope.of(WORLD, "survival/world", first)
        val group = ProfileScope.of(GROUP, "survival/world", first)
        val ignoredName = ProfileScope.of(WORLD, "survival/world", GlobalProfileKey.of(first.playerUUID, "OtherName"))
        val survival = scope.forProfileType(SURVIVAL)

        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            assertTrue(storage.readProfile(survival).join().isEmpty)
            val items = arrayOf<ItemStack?>(ItemStack.of(Material.DIAMOND, 3))
            val profile = PlayerProfile.newProfile(survival)
            profile.set(Sharables.INVENTORY, items)
            profile.set(Sharables.LAST_LOCATION, location)
            profile.set(Sharables.FIRE_TICKS, 12)
            val writes = listOf(storage.writeProfile(profile.snapshotForStorage()),
                health(storage, scope, CREATIVE, 9.0), health(storage, group, SURVIVAL, 15.0))
            assertEquals(listOf("CREATIVE", "SURVIVAL"), storage.listProfileTypes(ignoredName).join())
            writes.forEach { it.join() }
            storage.writePlayerNames(mapOf(first.playerUUID to first.playerName)).join()
        }

        MariaDbProfileStorage.open(settings).join().use { storage ->
            val profile = storage.readProfile(ignoredName.forProfileType(SURVIVAL)).join().orElseThrow()
            assertEquals(3, profile.get(Sharables.INVENTORY)[0]!!.amount)
            assertEquals(Material.DIAMOND, profile.get(Sharables.INVENTORY)[0]!!.type)
            assertEquals(12, profile.get(Sharables.FIRE_TICKS))
            assertLocationEquals(location, profile.get(Sharables.LAST_LOCATION))
            assertEquals(9.0, storedHealth(storage, scope, CREATIVE))
            assertEquals(15.0, storedHealth(storage, group, SURVIVAL))
            assertEquals(listOf("survival/world"), storage.listContainers(WORLD).join())
            assertEquals(listOf("StorageTest"), storage.listPlayerNames(WORLD, "survival/world").join())
        }
        sql().use { connection ->
            connection.query("SELECT payload FROM ${settings.tablePrefix()}profiles WHERE scope_type = 'WORLD' AND profile_type = 'SURVIVAL'") {
                result -> assertTrue(result.getString(1).contains(Regex("\\\"inventoryContents\\\":\\s*\\{\\\"0\\\":\\s*\\\"")))
            }
        }
    }

    @Test
    fun `scope clone rolls back on failed inserts and preserves unfamiliar modes and data`() {
        val from = ProfileScope.of(WORLD, "source", first)
        val to = ProfileScope.of(WORLD, "target", second)
        val profiles = settings.tablePrefix() + "profiles"
        val trigger = settings.tablePrefix() + "probe"
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            health(storage, from, SURVIVAL, 6.0).join()
            health(storage, to, CREATIVE, 7.0).join()
            sql().use { sql ->
                sql.execute("""
                    INSERT INTO $profiles (player_uuid, scope_type, scope_name, profile_type, payload)
                    SELECT player_uuid, scope_type, scope_name, 'FUTURE_MODE', payload FROM $profiles WHERE scope_name = 'source'
                """.trimIndent())
                sql.execute("""
                    CREATE TRIGGER $trigger BEFORE INSERT ON $profiles FOR EACH ROW
                    BEGIN
                        IF NEW.scope_name = 'target' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'probe'; END IF;
                    END
                """.trimIndent())
            }
            assertFailsWith<CompletionException> { storage.cloneScope(from, to).join() }
            assertEquals(7.0, storedHealth(storage, to, CREATIVE))
            assertEquals(listOf("CREATIVE"), storage.listProfileTypes(to).join())
            sql().use { it.execute("DROP TRIGGER $trigger") }

            storage.cloneProfiles(from, to, listOf(SURVIVAL)).join()
            assertEquals(listOf("CREATIVE", "SURVIVAL"), storage.listProfileTypes(to).join())
            storage.cloneProfiles(from, to, listOf(CREATIVE)).join()
            assertEquals(listOf("SURVIVAL"), storage.listProfileTypes(to).join())
            storage.cloneScope(from, to).join()
            assertEquals(listOf("FUTURE_MODE", "SURVIVAL"), storage.listProfileTypes(to).join())
            storage.deleteProfiles(to, listOf(SURVIVAL)).join()
            assertEquals(listOf("FUTURE_MODE"), storage.listProfileTypes(to).join())
            storage.deleteScope(to).join()
            assertTrue(storage.listProfileTypes(to).join().isEmpty())
            assertEquals(6.0, storedHealth(storage, from, SURVIVAL))
        }
    }

    @Test
    fun `global updates remain ordered and a rejected index update rolls back`() {
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            val moving = storage.modifyGlobalProfile(first) { it.setLastWorld("test-world").get() }
            val loading = storage.modifyGlobalProfile(first) { it.setLoadOnLogin(true).get() }
            val saved = storage.readGlobalProfile(first).join().orElseThrow()
            moving.join()
            loading.join()
            assertEquals("test-world", saved.lastWorld)
            assertTrue(saved.shouldLoadOnLogin())
            assertEquals(listOf(first.playerUUID), storage.listGlobalPlayerIds().join())

            val names = mapOf(first.playerUUID to first.playerName)
            storage.writePlayerNames(names).join()
            assertFailsWith<CompletionException> {
                storage.writePlayerNames(names + (second.playerUUID to "storagetest")).join()
            }
            assertEquals(names, storage.readPlayerNames().join())
            storage.deleteGlobalProfile(first).join()
            assertTrue(storage.readGlobalProfile(first).join().isEmpty)
        }
    }

    @Test
    fun `a query timeout fails without changing global metadata and later operations recover`() {
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            storage.modifyGlobalProfile(first) { it.setLastWorld("before").get() }.join()
            sql().use { connection ->
                connection.connection.autoCommit = false
                connection.query("SELECT player_uuid FROM ${settings.tablePrefix()}global_profiles FOR UPDATE") {
                    assertEquals(first.playerUUID.toString(), it.getString(1))
                }
                val failure = assertFailsWith<CompletionException> {
                    storage.modifyGlobalProfile(first) { it.setLastWorld("blocked").get() }.join()
                }
                assertTrue(failure.cause!!.message!!.contains("MariaDB could not modify global profile"))
                assertFalse(failure.cause!!.message!!.contains(settings.password()))
                connection.connection.rollback()
            }
            assertEquals("before", storage.readGlobalProfile(first).join().orElseThrow().lastWorld)
            storage.modifyGlobalProfile(first) { it.setLastWorld("after").get() }.join()
            assertEquals("after", storage.readGlobalProfile(first).join().orElseThrow().lastWorld)
        }
    }

    @Test
    fun `unsupported payload fails reads and writes without becoming an empty record`() {
        val scope = ProfileScope.of(WORLD, "corrupt", first)
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            health(storage, scope, SURVIVAL, 6.0).join()
            sql().use { it.execute("UPDATE ${settings.tablePrefix()}profiles SET payload = '{\"version\":99,\"data\":{}}'") }
            assertFailsWith<CompletionException> { storage.readProfile(scope.forProfileType(SURVIVAL)).join() }
            assertFailsWith<CompletionException> { health(storage, scope, SURVIVAL, 7.0).join() }
            assertEquals(listOf("SURVIVAL"), storage.listProfileTypes(scope).join())
        }
    }

    @Test
    fun `gameplay activation rejects another writer and replays its durable journal before serving reads`() {
        val id = UUID.randomUUID()
        val scope = ProfileScope.of(WORLD, "journal", first)
        val key = DatabaseState.Key.of(scope, SURVIVAL.name)
        val payload = PlayerProfileJsonSerializer.encodeRecord(mapOf("stats" to mapOf("hp" to "8.0")))
        val journal = DatabaseJournal(multiverseInventories.dataFolder.toPath().resolve("probe-journal"))
        val edit = DatabaseState.Edit.profiles(listOf(DatabaseState.ProfileEdit(key, payload)))
        journal.append(edit)
        val database = MariaDbProfileStorage.initialize(settings).join()
        database.acquireWriterLease().join()
        val state = DatabaseState(emptyMap(), emptyMap(), mapOf(first.playerUUID to first.playerName))
        database.verifyInstallation(id, state).join()
        MariaDbProfileStorage.open(settings).join().use { competitor ->
            assertFailsWith<CompletionException> { competitor.acquireWriterLease().join() }
            assertFailsWith<CompletionException> { competitor.verifyInstallation(UUID.randomUUID(), null).join() }
        }

        MariaDbLiveStorage(database, journal, 8, multiverseInventories.logger).use { live ->
            live.checkHealthy()
            assertEquals(8.0, live.readProfile(scope.forProfileType(SURVIVAL)).join().orElseThrow().get(Sharables.HEALTH))
            assertTrue(journal.entries().isEmpty())
            sql().use { it.execute("""
                CREATE TRIGGER ${settings.tablePrefix()}hold_write BEFORE INSERT ON ${settings.tablePrefix()}profiles FOR EACH ROW
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'probe'
            """.trimIndent()) }
            live.writeProfile(PlayerProfile.newProfile(scope.forProfileType(SURVIVAL)).apply { set(Sharables.HEALTH, 9.0) }).join()
            assertEquals(9.0, live.readProfile(scope.forProfileType(SURVIVAL)).join().orElseThrow().get(Sharables.HEALTH))
        }
        assertEquals(1, journal.entries().size)
        sql().use { it.execute("DROP TRIGGER ${settings.tablePrefix()}hold_write") }
        val reopened = MariaDbProfileStorage.open(settings).join()
        reopened.acquireWriterLease().join()
        reopened.verifyInstallation(id, null).join()
        assertEquals(8.0, storedHealth(reopened, scope, SURVIVAL))
        MariaDbLiveStorage(reopened, journal, 8, multiverseInventories.logger).use { live ->
            assertEquals(9.0, live.readProfile(scope.forProfileType(SURVIVAL)).join().orElseThrow().get(Sharables.HEALTH))
            assertEquals(9.0, storedHealth(reopened, scope, SURVIVAL))
            assertTrue(journal.entries().isEmpty())
        }
    }

    private fun health(storage: MariaDbProfileStorage, scope: ProfileScope, type: ProfileType, health: Double) =
        storage.writeProfile(PlayerProfile.newProfile(scope.forProfileType(type)).apply { set(Sharables.HEALTH, health) })

    private fun storedHealth(storage: MariaDbProfileStorage, scope: ProfileScope, type: ProfileType) =
        storage.readProfile(scope.forProfileType(type)).join().orElseThrow().get(Sharables.HEALTH)

    private fun sql() = FixtureConnection(DriverManager.getConnection(
        "jdbc:mariadb://127.0.0.1:${settings.port()}/${settings.database()}?sslMode=disable", settings.username(), settings.password()))

    private class FixtureConnection(val connection: java.sql.Connection) : AutoCloseable {
        fun execute(sql: String) {
            connection.createStatement().use { it.execute(sql) }
        }

        fun query(sql: String, read: (java.sql.ResultSet) -> Unit) {
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use {
                    assertTrue(it.next())
                    read(it)
                }
            }
        }

        override fun close() = connection.close()
    }
}
