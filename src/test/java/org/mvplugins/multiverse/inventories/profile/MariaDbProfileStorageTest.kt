package org.mvplugins.multiverse.inventories.profile

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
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
            assertEquals(1, storage.diagnostics().schemaVersion())
        }
        MariaDbProfileStorage.initialize(settings).join().close()
        sql().use { it.execute("UPDATE ${settings.tablePrefix()}schema_version SET version = 99") }

        val newer = assertFailsWith<CompletionException> { MariaDbProfileStorage.open(settings).join() }
        assertTrue(newer.cause!!.message!!.contains("schema version 99"))
        assertFailsWith<CompletionException> { MariaDbProfileStorage.initialize(settings).join() }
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
