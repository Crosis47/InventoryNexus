package org.mvplugins.multiverse.inventories.profile

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import net.minecraft.world.level.storage.LevelResource
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.attribute.Attribute
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mockbukkit.mockbukkit.MockBukkit
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.MultiverseInventories
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.history.HistoryStore
import org.mvplugins.multiverse.inventories.history.HistoryTrigger
import org.mvplugins.multiverse.inventories.mock.MVServerMock
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult.Status
import org.mvplugins.multiverse.inventories.profile.bulkedit.PlayerProfilesPayload
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey
import org.mvplugins.multiverse.inventories.profile.key.ContainerType.GROUP
import org.mvplugins.multiverse.inventories.profile.key.ContainerType.WORLD
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope
import org.mvplugins.multiverse.inventories.profile.key.ProfileType
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes.CREATIVE
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes.SPECTATOR
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes.SURVIVAL
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider
import java.io.IOException
import java.sql.DriverManager
import java.sql.Types
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun `current discovery sees pending additions and deletions across worlds and groups`() {
        startMariaDb()
        val source = serviceLocator.getService(ProfileDataSource::class.java)
        val live = serviceLocator.getService(ProfileStorage::class.java) as MariaDbLiveStorage
        val view = serviceLocator.getService(InventoryDataProvider::class.java)
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.enableGamemodeShareHandling = true
        val world = ProfileScope.of(WORLD, "archive", first)
        val group = ProfileScope.of(GROUP, "archive", first)
        val removed = world.forProfileType(SURVIVAL)
        val added = world.forProfileType(CREATIVE)
        val retained = group.forProfileType(SURVIVAL)
        val spectator = group.forProfileType(SPECTATOR)
        fun health(key: ProfileKey) =
            PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 9.0) }

        listOf(removed, retained, spectator, ProfileScope.of(WORLD, "elsewhere", second).forProfileType(SURVIVAL))
            .forEach { source.forBulkEdit().updatePlayerProfile(health(it)).join() }
        assertEquals(setOf(removed, retained, spectator), view.listProfiles(first).join().toSet())

        sql().use { sql ->
            sql.execute("LOCK TABLES ${settings.tablePrefix()}profiles WRITE")
            try {
                live.checkpointProfiles(listOf(health(added))).join()
                live.deleteProfiles(world, listOf(SURVIVAL)).join()
                val expected = mapOf(world to listOf("CREATIVE"), group to listOf("SPECTATOR", "SURVIVAL"))
                assertEquals(expected, source.listStoredProfiles(first).get(1, TimeUnit.SECONDS))
                assertEquals(setOf(added, retained, spectator), view.listProfiles(first).get(1, TimeUnit.SECONDS).toSet())
                assertEquals(emptyMap(), source.listStoredProfiles(GlobalProfileKey.of(UUID.randomUUID())).join())
                config.enableGamemodeShareHandling = false
                assertEquals(listOf(retained), view.listProfiles(first).join())
            } finally {
                sql.execute("UNLOCK TABLES")
            }
        }

        live.publish { CompletableFuture.completedFuture(Unit) }.join()
        val online = GlobalProfileKey.of(server.addPlayer("LiveOnly"))
        assertNotNull(online.onlinePlayer)
        assertTrue(source.listStoredProfiles(online).join().isEmpty())
        val routes = view.listProfiles(online).join()
        assertTrue(routes.isNotEmpty())
        assertTrue(routes.all { it.playerUUID == online.playerUUID && it.profileType == SURVIVAL })
    }

    @Test
    fun `console metadata batches wait for publication beyond queue capacity and survive restart`() {
        startMariaDb()
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val targets = seedMetadataProfiles(data, 8)
        val table = "${settings.tablePrefix()}global_profiles"
        val lock = "${settings.tablePrefix()}metadata"
        sql().use { gate ->
            gate.query("SELECT GET_LOCK('$lock', 0)") { assertEquals(1, it.getInt(1)) }
            gate.execute("""
                CREATE TRIGGER ${settings.tablePrefix()}metadata_gate BEFORE UPDATE ON $table
                FOR EACH ROW BEGIN
                    IF NEW.player_uuid = '${targets.first().playerUUID}' THEN
                        DO GET_LOCK('$lock', 8);
                        DO RELEASE_LOCK('$lock');
                    END IF;
                END
            """.trimIndent())
            confirmMetadata("last-world edited", targets)
            assertEquals(listOf("edited") + List(7) { "original" },
                targets.map { data.getExistingGlobalProfile(it).join().get().lastWorld })
            assertEquals(setOf(listOf("8")), gate.rows("SELECT COUNT(*) FROM $table WHERE last_world = 'original'"))
            assertFalse(consoleMessages().any { it.startsWith("Bulk edit action completed") })
            gate.query("SELECT RELEASE_LOCK('$lock')") { assertEquals(1, it.getInt(1)) }
        }
        assertContains(awaitMetadataSummary(), "Successfully processed 8 targets.")
        confirmMetadata("load-on-login yes", targets)
        assertContains(awaitMetadataSummary(), "Successfully processed 8 targets.")
        sql().use { db ->
            assertEquals(setOf(listOf("8")),
                db.rows("SELECT COUNT(*) FROM $table WHERE last_world = 'edited' AND load_on_login = TRUE"))
        }

        val files = stopAndCaptureData()
        startMariaDb { folder -> restoreData(folder, files) }
        val restarted = serviceLocator.getService(ProfileDataSource::class.java)
        assertEquals(8, targets.count { target ->
            val profile = restarted.getExistingGlobalProfile(target).join().get()
            profile.lastWorld == "edited" && profile.shouldLoadOnLogin()
        })
    }

    @Test
    fun `console metadata result counts committed and rejected SQL writes separately`() {
        startMariaDb()
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val targets = seedMetadataProfiles(data, 2)
        val rejected = targets.last()
        val table = "${settings.tablePrefix()}global_profiles"
        sql().use { db ->
            db.execute("""
                CREATE TRIGGER ${settings.tablePrefix()}reject_metadata BEFORE UPDATE ON $table
                FOR EACH ROW BEGIN
                    IF NEW.player_uuid = '${rejected.playerUUID}' THEN
                        SIGNAL SQLSTATE '23000' SET MESSAGE_TEXT = 'fixture rejected metadata';
                    END IF;
                END
            """.trimIndent())
        }
        confirmMetadata("last-world edited", targets)
        val output = awaitMetadataSummary()
        assertContains(output, "Successfully processed 1 targets.")
        assertTrue(output.any { it.startsWith("Storage failed for 1 targets.") }, output.toString())
        assertTrue(output.any { it.startsWith("Failed to modify last-world for ${rejected.playerName}.") }, output.toString())
        sql().use { db ->
            assertEquals(setOf(listOf(targets.first().playerUUID.toString(), "edited"),
                listOf(rejected.playerUUID.toString(), "original")),
                db.rows("SELECT player_uuid, last_world FROM $table"))
        }
    }

    private fun seedMetadataProfiles(data: ProfileDataSource, count: Int) = (1..count).map {
        GlobalProfileKey.of(UUID.randomUUID(), "Meta$it").also { key ->
            data.forBulkEdit().modifyGlobalProfile(key) { profile -> profile.setLastWorld("original").get() }.join()
        }
    }

    private fun confirmMetadata(args: String, targets: List<GlobalProfileKey>) {
        val console = server.consoleSender
        assertTrue(server.dispatchCommand(console,
            "inventorynexus bulkedit globalprofile modify $args ${targets.joinToString(",") { it.playerName }}"))
        val prompt = Regex("Run /inventorynexus confirm (\\d+) within 30 seconds\\.")
        val output = consoleMessages()
        val code = assertNotNull(output.firstNotNullOfOrNull(prompt::matchEntire), output.toString()).groupValues[1]
        assertTrue(server.dispatchCommand(console, "inventorynexus confirm $code"))
    }

    private fun awaitMetadataSummary(): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val output = mutableListOf<String>()
        while (output.none { it.startsWith("Bulk edit action completed") }) {
            assertTrue(System.nanoTime() < deadline, output.toString())
            server.scheduler.performOneTick()
            output.addAll(consoleMessages())
            Thread.sleep(2)
        }
        return output
    }

    private fun consoleMessages() = generateSequence { server.consoleSender.nextComponentMessage() }
        .map(PlainTextComponentSerializer.plainText()::serialize).toList()

    @Test
    fun `over-capacity bulk edits publish in order and preserve results across restart`() {
        startMariaDb()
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
        val unknown = DatabaseState.Key.of(group.scope(), "LEGACY")
        val payload = PlayerProfileJsonSerializer.encodeRecord(mapOf("stats" to mapOf("hp" to "12.0")))
        database.apply(DatabaseState.Edit.profiles(listOf(DatabaseState.ProfileEdit(unknown, payload)))).join()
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
            assertEquals(mapOf(world.scope() to listOf("SURVIVAL"), group.scope() to listOf("LEGACY", "SURVIVAL")),
                live.listStoredProfiles(first).join())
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
    fun `normal startup backs up and upgrades a version one installation`() {
        val installation = UUID.randomUUID()
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            storage.verifyInstallation(installation, DatabaseState(emptyMap(), emptyMap(), emptyMap())).join()
            storage.modifyGlobalProfile(first) { it.setLastWorld("original") }.join()
            health(storage, ProfileScope.of(WORLD, "original", first), SURVIVAL, 12.0).join()
        }
        sql().use {
            it.execute("ALTER TABLE ${settings.tablePrefix()}global_profiles DROP COLUMN inventory_reloads")
            it.execute("UPDATE ${settings.tablePrefix()}schema_version SET version = 1")
        }
        assertFailsWith<CompletionException> { MariaDbProfileStorage.open(settings).join() }

        val journalName = "00000000000000000001.pending"
        startMariaDb(legacySetup = true) { folder ->
            Files.writeString(folder.resolve("mariadb-active.id"), installation.toString())
            val oldJournal = DatabaseJournal(folder.resolve("mariadb-journal").resolve(installation.toString()))
            assertEquals(journalName, oldJournal.append(DatabaseState.Edit.names(mapOf(first.playerUUID to first.playerName))).fileName.toString())
        }
        assertFalse(serviceLocator.getService(InventoriesConfig::class.java).config.contains("storage.mariadb.setup"))
        val folder = multiverseInventories.dataFolder.toPath()
        val backup = onlyBackup(folder)
        val prefix = settings.tablePrefix()
        ZipFile(backup.toFile()).use { zip ->
            assertNotNull(zip.getEntry("journal/$journalName"))
            val restoreSql = zip.getInputStream(zip.getEntry("database.sql")).bufferedReader().use { it.readText() }
            assertFalse(restoreSql.contains("inventory_reloads"))
            val restored = prefix + "restore_"
            sql().use { conn ->
                restoreSql.replace("`$prefix", "`$restored").split(";\n").filter { it.isNotBlank() }.forEach { conn.execute(it) }
                conn.query("SELECT last_world FROM ${restored}global_profiles") { assertEquals("original", it.getString(1)) }
                conn.query("SELECT version FROM ${restored}schema_version") { assertEquals(1, it.getInt(1)) }
            }
        }
        assertFalse(Files.exists(folder.resolve("mariadb-journal").resolve(installation.toString()).resolve(journalName)))
        MariaDbProfileStorage.open(settings).join().use { storage ->
            val global = storage.readGlobalProfile(first).join().orElseThrow()
            assertEquals("original", global.lastWorld)
            assertTrue(global.inventoryReloads().isEmpty())
            assertEquals(mapOf(first.playerUUID to first.playerName), storage.readPlayerNames().join())
            assertEquals(12.0, storedHealth(storage, ProfileScope.of(WORLD, "original", first), SURVIVAL))
        }
    }

    @Test
    fun `first MariaDB startup imports JSON and a second startup selects the existing database`() {
        val key = ProfileScope.of(WORLD, "old-json", first).forProfileType(SURVIVAL)
        serviceLocator.getService(ProfileDataSource::class.java).updatePlayerProfile(
            PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 14.0) }).join()
        val json = stopAndCaptureData()
        startMariaDb { restoreData(it, json) }
        assertEquals(14.0, serviceLocator.getService(ProfileDataSource::class.java).getPlayerProfile(key).join().get(Sharables.HEALTH))
        serviceLocator.getService(ProfileDataSource::class.java).forBulkEdit().updatePlayerProfile(
            PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 17.0) }).join()
        val active = stopAndCaptureData()
        startMariaDb { restoreData(it, active) }
        assertEquals(17.0, serviceLocator.getService(ProfileDataSource::class.java).getPlayerProfile(key).join().get(Sharables.HEALTH))
    }

    @Test
    fun `schema upgrade checks identity and stops before changing data when backup or ALTER is unavailable`() {
        val installation = UUID.randomUUID()
        val prefix = settings.tablePrefix()
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            storage.verifyInstallation(installation, DatabaseState(emptyMap(), emptyMap(), emptyMap())).join()
        }
        sql().use {
            it.execute("ALTER TABLE ${prefix}global_profiles DROP COLUMN inventory_reloads")
            it.execute("UPDATE ${prefix}schema_version SET version = 1")
        }
        val folder = multiverseInventories.dataFolder.toPath()
        val backups = folder.resolve("permission-test")
        val journal = DatabaseJournal(folder.resolve("permission-journal"))
        val badBackupPath = Files.createTempFile(folder, "not-a-directory", ".tmp")
        MariaDbProfileStorage.openForStartup(settings).join().use { storage ->
            storage.acquireWriterLease().join()
            assertFailsWith<CompletionException> {
                storage.openInstallation(UUID.randomUUID(), backups, journal) {}.join()
            }
            assertFalse(Files.exists(backups))
            assertFailsWith<CompletionException> {
                storage.openInstallation(installation, badBackupPath, journal) {}.join()
            }
        }
        sql().use { it.query("SELECT version FROM ${prefix}schema_version") { assertEquals(1, it.getInt(1)) } }

        // The hosted CI account can exercise the checks above without global user-management grants.
        if (settings.username() == "root") {
            val account = "inx_${UUID.randomUUID().toString().take(12).replace("-", "")}"
            val password = UUID.randomUUID().toString()
            val login = "'$account'@'127.0.0.1'"
            val database = MariaDbBackup.quote(settings.database())
            val globals = "$database.${MariaDbBackup.quote(prefix + "global_profiles")}"
            sql().use { it.execute("CREATE USER $login IDENTIFIED BY '$password'") }
            try {
                sql().use { it.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON $database.* TO $login") }
                val limited = MariaDbStorageSettings(settings.host(), settings.port(), settings.database(),
                    account, password, prefix, false, 2, 0, 1200, 2, 12, Duration.ofSeconds(8))
                MariaDbProfileStorage.openForStartup(limited).join().use { storage ->
                    storage.acquireWriterLease().join()
                    val failure = assertFailsWith<CompletionException> {
                        storage.openInstallation(installation, backups, journal) {}.join()
                    }
                    assertTrue(failure.cause!!.message!!.contains("grant ALTER on $globals"))
                }
                sql().use { conn ->
                    conn.query("SELECT version FROM ${prefix}schema_version") { assertEquals(1, it.getInt(1)) }
                    conn.query("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() " +
                        "AND TABLE_NAME = '${prefix}global_profiles' AND COLUMN_NAME = 'inventory_reloads'") { assertEquals(0, it.getInt(1)) }
                    conn.execute("GRANT ALTER ON $globals TO $login")
                }
                MariaDbProfileStorage.openForStartup(limited).join().use { storage ->
                    storage.acquireWriterLease().join()
                    storage.openInstallation(installation, backups, journal) {}.join()
                }
                sql().use { it.query("SELECT version FROM ${prefix}schema_version") { assertEquals(2, it.getInt(1)) } }
            } finally {
                sql().use { it.execute("DROP USER $login") }
            }
        }
    }

    @Test
    fun `the admin GUI schedules a seasonal reset only after confirmation with reset permission`() {
        startMariaDb()
        val admin = server.addPlayer("SeasonAdmin").apply { isOp = false }
        val access = assertNotNull(admin.addAttachment(multiverseInventories))
        access.setPermission("inventorynexus.history", true)
        val storage = multiverseInventories.storageRuntime
        fun click(slot: Int) {
            val event = InventoryClickEvent(admin.openInventory, InventoryType.SlotType.CONTAINER, slot,
                ClickType.LEFT, InventoryAction.PICKUP_ALL)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled)
            server.scheduler.performOneTick()
        }
        fun open() = assertTrue(server.dispatchCommand(admin, "inventorynexus admin"))

        open()
        assertNull(admin.openInventory.topInventory.getItem(13))
        access.setPermission("inventorynexus.history", false)
        access.setPermission("inventorynexus.storage.reset", true)
        open()
        assertEquals(Material.TNT, admin.openInventory.topInventory.getItem(13)?.type)
        click(13)
        assertEquals(Material.BOOK, admin.openInventory.topInventory.getItem(11)?.type)
        assertEquals(Material.TNT, admin.openInventory.topInventory.getItem(15)?.type)
        assertFalse(storage.isSeasonalResetScheduled())
        click(15)
        assertFalse(storage.isSeasonalResetScheduled())
        assertEquals(Material.RED_STAINED_GLASS_PANE, admin.openInventory.topInventory.getItem(11)?.type)
        fun lore(slot: Int) = assertNotNull(admin.openInventory.topInventory.getItem(slot)?.lore())
            .joinToString(" ") { PlainTextComponentSerializer.plainText().serialize(it) }
        assertContains(lore(11), "Stop the server")
        assertContains(lore(11), "matching copies of Minecraft player data, InventoryNexus plugin data")
        assertContains(lore(11), "coordinated external backup")
        assertContains(lore(13), "Automatic ZIP: InventoryNexus tables, markers and pending writes")
        click(15)
        assertEquals(Material.BOOK, admin.openInventory.topInventory.getItem(11)?.type)
        click(11)
        click(22)
        assertFalse(storage.isSeasonalResetScheduled())
        open()
        click(13)
        click(11)
        access.setPermission("inventorynexus.storage.reset", false)
        click(11)
        assertFalse(storage.isSeasonalResetScheduled())
        access.setPermission("inventorynexus.storage.reset", true)
        click(11)
        assertTrue(storage.isSeasonalResetScheduled())
        assertEquals(Material.CLOCK, admin.openInventory.topInventory.getItem(13)?.type)
        click(13)
        assertTrue(storage.isSeasonalResetScheduled())
        val marker = multiverseInventories.dataFolder.toPath().resolve("mariadb-seasonal-reset.pending")
        val request = Files.readAllLines(marker)
        assertEquals(2, request.size)

        val stopped = stopAndCaptureData()
        val progress = """{"minecraft:story/mine_stone":{"done":true}}"""
        lateinit var advancements: Path
        startMariaDb { folder ->
            restoreData(folder, stopped)
            val worldRoot = server.addSimpleWorld("world").worldFolder.toPath()
            advancements = Files.createDirectories(worldRoot.resolve("players/advancements"))
            Files.writeString(advancements.resolve("${second.playerUUID}.json"), progress)
        }
        assertEquals(request[1], multiverseInventories.storageRuntime.resetGeneration().orElseThrow().toString())
        assertEquals(progress, Files.readString(advancements.resolve("${second.playerUUID}.json")))
        assertFalse(Files.exists(advancements.resolveSibling("advancements-before-seasonal-reset-${request[1]}")))
    }

    @Test
    fun `confirmed seasonal reset backs up and clears only its own records before the next login`() {
        startMariaDb(historyEnabled = true)
        val data = serviceLocator.getService(ProfileDataSource::class.java).forBulkEdit()
        val scope = ProfileScope.of(WORLD, "world", first)
        data.updatePlayerProfile(PlayerProfile.newProfile(scope.forProfileType(SURVIVAL)).apply { set(Sharables.HEALTH, 13.0) }).join()
        data.modifyGlobalProfile(first) { it.setLastWorld("old-season") }.join()
        multiverseInventories.storageRuntime.history().orElseThrow().record(HistoryStore.Capture(
            first.playerUUID, first.playerName, "world", "SURVIVAL", "old", Instant.now(), HistoryTrigger.MANUAL,
            1, 1, 1, byteArrayOf(0, 127, -1))).join()
        val prefix = settings.tablePrefix()
        sql().use { it.execute("CREATE TABLE ${prefix}unrelated (id INT PRIMARY KEY)") }
        sql().use { it.execute("INSERT INTO ${prefix}unrelated VALUES (7)") }

        val admin = server.addPlayer("SeasonAdmin").apply { isOp = false }
        val permission = assertNotNull(admin.addAttachment(multiverseInventories))
        permission.setPermission("inventorynexus.storage.reset", true)
        val resetFile = multiverseInventories.dataFolder.toPath().resolve("mariadb-seasonal-reset.pending")
        val deniedOtp = queueReset(admin)
        assertFalse(Files.exists(resetFile))
        permission.setPermission("inventorynexus.storage.reset", false)
        assertTrue(server.dispatchCommand(admin, "inventorynexus confirm $deniedOtp"))
        assertFalse(Files.exists(resetFile))
        permission.setPermission("inventorynexus.storage.reset", true)
        val allowedOtp = queueReset(admin, clearAdvancements = true)
        assertTrue(server.dispatchCommand(admin, "inventorynexus confirm $allowedOtp"))
        assertTrue(Files.isRegularFile(resetFile))
        assertEquals("clear-advancements", Files.readAllLines(resetFile).last())
        assertEquals(13.0, data.getPlayerProfile(scope.forProfileType(SURVIVAL)).join().get(Sharables.HEALTH))
        val installation = Files.readString(multiverseInventories.dataFolder.toPath().resolve("mariadb-active.id")).trim()
        val stopped = stopAndCaptureData()
        val requestId = stopped.getValue("mariadb-seasonal-reset.pending").decodeToString().lines()[1]
        val offlineProgress = "${second.playerUUID}.json"
        val progress = """{"minecraft:story/mine_stone":{"done":true}}"""
        fun nativeFixture(root: Path) {
            for (parent in listOf(root, root.resolve("players"))) {
                val advancements = Files.createDirectories(parent.resolve("advancements"))
                Files.writeString(advancements.resolve(offlineProgress), progress)
            }
            val stats = Files.createDirectories(root.resolve("players/stats"))
            Files.writeString(stats.resolve(offlineProgress), "{}")
        }
        val tables = listOf("profiles", "global_profiles", "player_names", "history_snapshots", "history_payloads", "unrelated")
        fun rows() = sql().use { conn -> tables.associateWith { conn.rows("SELECT * FROM $prefix$it") } }
        val previousRows = rows()
        lateinit var worldRoot: Path
        lateinit var conflict: Path
        startMariaDb(historyEnabled = true, expectSuccess = false, serverFactory = ::AdvancementServerMock) { folder ->
            restoreData(folder, stopped)
            val oldJournal = DatabaseJournal(folder.resolve("mariadb-journal").resolve(installation))
            oldJournal.append(DatabaseState.Edit.names(mapOf(first.playerUUID to first.playerName)))
            worldRoot = (server as AdvancementServerMock).root
            nativeFixture(worldRoot)
            conflict = Files.createDirectory(worldRoot.resolve("advancements-before-seasonal-reset-$requestId"))
        }
        val failedFolder = multiverseInventories.dataFolder.toPath()
        assertEquals(previousRows, rows())
        assertContentEquals(stopped.getValue("mariadb-seasonal-reset.pending"),
            Files.readAllBytes(failedFolder.resolve("mariadb-seasonal-reset.pending")))
        assertFalse(Files.exists(failedFolder.resolve("mariadb-seasonal-generation.id")))
        assertEquals(progress, Files.readString(worldRoot.resolve("players/advancements").resolve(offlineProgress)))
        assertEquals(progress, Files.readString(worldRoot.resolve("advancements").resolve(offlineProgress)))
        val verifiedArchive = Files.readAllBytes(onlyBackup(failedFolder))
        Files.delete(conflict)
        val retry = stopAndCaptureData()
        startMariaDb(historyEnabled = true, serverFactory = ::AdvancementServerMock) { folder ->
            restoreData(folder, retry)
            server.addSimpleWorld("secondary")
            server.addSimpleWorld("world")
            worldRoot = (server as AdvancementServerMock).root
            nativeFixture(worldRoot)
        }
        val folder = multiverseInventories.dataFolder.toPath()
        assertContentEquals(verifiedArchive, Files.readAllBytes(onlyBackup(folder)))
        assertFalse(Files.exists(folder.resolve("mariadb-seasonal-reset.pending")))
        ZipFile(onlyBackup(folder).toFile()).use { zip ->
            assertNotNull(zip.getEntry("journal/00000000000000000001.pending"))
            val backup = zip.getInputStream(zip.getEntry("database.sql")).bufferedReader().use { it.readText() }
            assertTrue(backup.contains("X'007fff'"))
            assertFalse(backup.contains("${prefix}unrelated"))
        }
        MariaDbProfileStorage.open(settings).join().use { storage ->
            assertTrue(storage.readProfile(scope.forProfileType(SURVIVAL)).join().isEmpty)
            assertTrue(storage.readGlobalProfile(first).join().isEmpty)
            assertTrue(storage.readPlayerNames().join().isEmpty())
        }
        sql().use { conn ->
            conn.query("SELECT COUNT(*) FROM ${prefix}history_snapshots") { assertEquals(0, it.getInt(1)) }
            conn.query("SELECT COUNT(*) FROM ${prefix}history_payloads") { assertEquals(0, it.getInt(1)) }
            conn.query("SELECT id FROM ${prefix}unrelated") { assertEquals(7, it.getInt(1)) }
        }
        val generation = multiverseInventories.storageRuntime.resetGeneration().orElseThrow()
        assertEquals(requestId, generation.toString())
        for (parent in listOf(worldRoot, worldRoot.resolve("players"))) {
            assertFalse(Files.exists(parent.resolve("advancements").resolve(offlineProgress)))
            val backup = parent.resolve("advancements-before-seasonal-reset-$generation")
            assertContains(Files.readString(backup.resolve(offlineProgress)), "minecraft:story/mine_stone")
            Files.createDirectories(parent.resolve("advancements"))
        }
        SeasonalAdvancements.archive(worldRoot, generation) { error("A retry moved an already archived directory") }
        assertFailsWith<IOException> {
            SeasonalAdvancements.archive(worldRoot.resolve("missing-world"), generation) { error("Unverified root was archived") }
        }
        assertTrue(Files.exists(worldRoot.resolve("players/stats").resolve(offlineProgress)))
        val world = server.getWorld("world")!!
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        val seasonal = groups.newEmptyGroup("seasonal")
        seasonal.addWorld(world.name)
        listOf(Sharables.HEALTH, Sharables.LEVEL, Sharables.EXPERIENCE, Sharables.TOTAL_EXPERIENCE,
                Sharables.FOOD_LEVEL, Sharables.ENDER_CHEST).forEach(seasonal.disabledShares::add)
        groups.updateGroup(seasonal)
        val returning = PlayerMock(server, first.playerName, first.playerUUID)
        returning.teleport(world.spawnLocation.clone().add(30.0, 0.0, 20.0))
        returning.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        returning.enderChest.setItem(0, ItemStack.of(Material.EMERALD, 5))
        returning.getAttribute(Attribute.MAX_HEALTH)!!.baseValue = 28.0
        returning.health = 7.0
        returning.level = 17
        returning.exp = 0.5f
        returning.totalExperience = 300
        returning.foodLevel = 9
        server.addPlayer(returning)
        assertTrue(returning.isOnline)
        assertTrue(returning.inventory.getItem(0)?.isEmpty ?: true)
        assertTrue(returning.enderChest.getItem(0)?.isEmpty ?: true)
        assertLocationEquals(world.spawnLocation, returning.location)
        assertEquals(20.0, returning.getAttribute(Attribute.MAX_HEALTH)!!.baseValue)
        assertEquals(20.0, returning.health)
        assertEquals(0, returning.level)
        assertEquals(0f, returning.exp)
        assertEquals(0, returning.totalExperience)
        assertEquals(20, returning.foodLevel)
        assertFalse(serviceLocator.getService(PlayerInventoryCheckpoints::class.java).needsSeasonalReset(returning, generation))

        multiverseInventories.storageRuntime.scheduleSeasonalReset()
        val next = Files.readAllLines(folder.resolve("mariadb-seasonal-reset.pending"))[1]
        val nextStartup = stopAndCaptureData()
        startMariaDb(historyEnabled = true) { restoreData(it, nextStartup) }
        val backups = multiverseInventories.dataFolder.toPath().resolve("mariadb-backups")
        Files.list(backups).use { files ->
            assertEquals(setOf("before-seasonal-reset-$installation-$generation.zip", "before-seasonal-reset-$installation-$next.zip"),
                files.map { it.fileName.toString() }.toList().toSet())
        }
    }

    @Test
    fun `unverified main world blocks Clear before SQL changes and a known empty world can retry`() {
        startMariaDb()
        val scope = ProfileScope.of(WORLD, "world", first)
        val data = serviceLocator.getService(ProfileDataSource::class.java).forBulkEdit()
        data.updatePlayerProfile(PlayerProfile.newProfile(scope.forProfileType(SURVIVAL)).apply {
            set(Sharables.HEALTH, 13.0)
        }).join()
        val prefix = settings.tablePrefix()
        sql().use {
            it.execute("CREATE TABLE ${prefix}unrelated (id INT PRIMARY KEY)")
            it.execute("INSERT INTO ${prefix}unrelated VALUES (7)")
        }
        val tables = listOf("profiles", "global_profiles", "player_names", "unrelated")
        fun rows() = sql().use { conn -> tables.associateWith { conn.rows("SELECT * FROM $prefix$it") } }
        val previousRows = rows()
        val requestFile = "mariadb-seasonal-reset.pending"
        val generationFile = "mariadb-seasonal-generation.id"
        multiverseInventories.storageRuntime.scheduleSeasonalReset(true)
        val stopped = stopAndCaptureData()
        val request = stopped.getValue(requestFile)
        lateinit var decoy: Path
        val startupErrors = mutableListOf<Throwable>()
        startMariaDb(expectSuccess = false) { folder ->
            restoreData(folder, stopped)
            val root = server.addSimpleWorld("secondary").worldFolder.toPath()
            decoy = Files.createDirectories(root.resolve("advancements")).resolve("offline.json")
            Files.writeString(decoy, "{}")
            multiverseInventories.logger.addHandler(object : Handler() {
                override fun publish(record: LogRecord) { record.thrown?.let(startupErrors::add) }
                override fun flush() {}
                override fun close() {}
            })
        }
        val folder = multiverseInventories.dataFolder.toPath()
        assertTrue(startupErrors.any { error ->
            generateSequence(error) { it.cause }.any { it.message.orEmpty().contains("Check the configured world path") }
        })
        assertEquals(previousRows, rows())
        assertContentEquals(request, Files.readAllBytes(folder.resolve(requestFile)))
        assertFalse(Files.exists(folder.resolve(generationFile)))
        assertFalse(Files.exists(folder.resolve("mariadb-backups")))
        assertEquals("{}", Files.readString(decoy))
        assertFalse(server.addPlayer("ResetBlocked").isOnline)

        val retry = stopAndCaptureData()
        lateinit var root: Path
        startMariaDb(serverFactory = ::AdvancementServerMock) {
            restoreData(it, retry)
            root = Files.createDirectory((server as AdvancementServerMock).root)
        }
        val applied = multiverseInventories.dataFolder.toPath()
        assertFalse(Files.exists(applied.resolve(requestFile)))
        assertEquals(request.decodeToString().lines().take(2), Files.readAllLines(applied.resolve(generationFile)))
        assertEquals(previousRows.getValue("unrelated"), rows().getValue("unrelated"))
        assertTrue(rows().getValue("profiles").isEmpty())
        Files.list(root).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun `seasonal reset resumes after deletes commit before generation publication`() = assertResetRecovery(false)

    @Test
    fun `seasonal reset finalizes a published generation without deleting its data`() = assertResetRecovery(true)

    private fun assertResetRecovery(interruptAfterPublication: Boolean) {
        startMariaDb(historyEnabled = true)
        val scope = ProfileScope.of(WORLD, "world", first)
        val key = scope.forProfileType(SURVIVAL)
        val data = serviceLocator.getService(ProfileDataSource::class.java).forBulkEdit()
        data.updatePlayerProfile(PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 13.0) }).join()
        data.modifyGlobalProfile(first) { it.setLastWorld("previous-season") }.join()
        multiverseInventories.storageRuntime.history().orElseThrow().record(HistoryStore.Capture(
            first.playerUUID, first.playerName, "world", "SURVIVAL", "old", Instant.now(), HistoryTrigger.MANUAL,
            1, 1, 1, byteArrayOf(0, 127, -1))).join()
        val prefix = settings.tablePrefix()
        val tables = listOf("schema_version", "activation", "profiles", "global_profiles", "player_names",
            "history_version", "history_snapshots", "history_payloads")
        val previousRows = sql().use { conn ->
            conn.execute("CREATE TABLE ${prefix}unrelated (id INT PRIMARY KEY)")
            conn.execute("INSERT INTO ${prefix}unrelated VALUES (7)")
            tables.associateWith { conn.rows("SELECT * FROM $prefix$it") }
        }
        multiverseInventories.storageRuntime.scheduleSeasonalReset(true)
        val requestFile = "mariadb-seasonal-reset.pending"
        val generationFile = "mariadb-seasonal-generation.id"
        val stopped = stopAndCaptureData()
        val (installation, request) = stopped.getValue(requestFile).decodeToString().trim().lines()
        val previous = UUID.randomUUID()
        val oldMarker = "$installation\n$previous\n"
        val journalRoot = Path.of("mariadb-journal", installation)
        val oldJournal = journalRoot.resolve(previous.toString())
        val oldEdit = DatabaseState.Edit.names(mapOf(second.playerUUID to second.playerName))
        lateinit var pending: Path
        startMariaDb(historyEnabled = true, expectSuccess = false, serverFactory = ::AdvancementServerMock) { folder ->
            restoreData(folder, stopped)
            Files.createDirectory((server as AdvancementServerMock).root)
            val marker = folder.resolve(generationFile)
            Files.writeString(marker, oldMarker)
            pending = DatabaseJournal(folder.resolve(oldJournal)).append(oldEdit)
            multiverseInventories.logger.addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    if (!interruptAfterPublication && record.message.startsWith("Verified InventoryNexus MariaDB backup at ")) {
                        Files.delete(marker)
                        Files.createDirectory(marker)
                        Files.createFile(marker.resolve("block-publication"))
                    }
                    if (interruptAfterPublication && record.message == "Published InventoryNexus seasonal generation $request") {
                        error("fixture interrupted startup before pending request removal")
                    }
                }

                override fun flush() {}
                override fun close() {}
            })
        }
        val interrupted = multiverseInventories.dataFolder.toPath()
        val marker = interrupted.resolve(generationFile)
        val requestBytes = stopped.getValue(requestFile)
        val publishedBytes = "$installation\n$request\n".encodeToByteArray()
        assertContentEquals(requestBytes, Files.readAllBytes(interrupted.resolve(requestFile)))
        if (interruptAfterPublication) {
            assertContentEquals(publishedBytes, Files.readAllBytes(marker))
        } else {
            Files.delete(marker.resolve("block-publication"))
            Files.delete(marker)
            Files.writeString(marker, oldMarker)
        }
        server.addSimpleWorld("world")
        assertFalse(server.addPlayer("ResetBlocked").isOnline)
        sql().use { conn ->
            listOf("profiles", "global_profiles", "player_names", "history_snapshots", "history_payloads").forEach {
                assertTrue(conn.rows("SELECT * FROM $prefix$it").isEmpty(), "SQL deletion had to commit before interruption")
            }
            conn.query("SELECT id FROM ${prefix}unrelated") { assertEquals(7, it.getInt(1)) }
        }
        val archive = onlyBackup(interrupted)
        assertEquals("before-seasonal-reset-$installation-$request.zip", archive.fileName.toString())
        val originalArchive = Files.readAllBytes(archive)
        val oldPending = Files.readAllBytes(pending)
        val pendingName = pending.fileName.toString()

        // Seed accepted data under the published generation while its request still exists.
        val freshScope = ProfileScope.of(WORLD, "world", second)
        val freshKey = freshScope.forProfileType(SURVIVAL)
        if (interruptAfterPublication) {
            MariaDbProfileStorage.open(settings).join().use { health(it, freshScope, SURVIVAL, 16.0).join() }
            DatabaseJournal(interrupted.resolve(journalRoot).resolve(request))
                .append(DatabaseState.Edit.names(mapOf(first.playerUUID to first.playerName)))
        }
        repeat(2) {
            val restart = stopAndCaptureData()
            startMariaDb(historyEnabled = true,
                serverFactory = if (!interruptAfterPublication && it == 0) ::AdvancementServerMock else ::MVServerMock) { folder ->
                restoreData(folder, restart)
                (server as? AdvancementServerMock)?.let { Files.createDirectory(it.root) }
            }
            val folder = multiverseInventories.dataFolder.toPath()
            assertEquals(UUID.fromString(request), multiverseInventories.storageRuntime.resetGeneration().orElseThrow())
            assertFalse(Files.exists(folder.resolve(requestFile)))
            assertContentEquals(publishedBytes, Files.readAllBytes(folder.resolve(generationFile)))
            assertEquals(archive.fileName, onlyBackup(folder).fileName)
            assertContentEquals(originalArchive, Files.readAllBytes(onlyBackup(folder)))
            assertContentEquals(oldPending, Files.readAllBytes(folder.resolve(oldJournal).resolve(pendingName)))
            sql().use { conn -> conn.query("SELECT id FROM ${prefix}unrelated") { assertEquals(7, it.getInt(1)) } }
            MariaDbProfileStorage.open(settings).join().use { storage ->
                assertTrue(storage.readProfile(key).join().isEmpty)
                assertEquals(if (interruptAfterPublication) 16.0 else null,
                    storage.readProfile(freshKey).join().orElse(null)?.get(Sharables.HEALTH))
                assertEquals(if (interruptAfterPublication) mapOf(first.playerUUID to first.playerName) else emptyMap(),
                    storage.readPlayerNames().join())
            }
        }

        server.addSimpleWorld("world")
        val returning = PlayerMock(server, first.playerName, first.playerUUID)
        returning.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        server.addPlayer(returning)
        assertTrue(returning.isOnline)
        assertTrue(returning.inventory.getItem(0)?.isEmpty ?: true)

        val folder = multiverseInventories.dataFolder.toPath()
        ZipFile(onlyBackup(folder).toFile()).use { zip ->
            assertEquals(installation, zip.getInputStream(zip.getEntry("mariadb-active.id")).reader().readText().trim())
            assertEquals(oldMarker, zip.getInputStream(zip.getEntry(generationFile)).reader().readText())
            val archivedPending = zip.getInputStream(zip.getEntry("journal/$pendingName")).readAllBytes()
            assertContentEquals(oldPending, archivedPending)
            val restoreFolder = Files.createTempDirectory(folder, "seasonal-restore-")
            val restoredJournal = DatabaseJournal(restoreFolder.resolve(oldJournal))
            val restoredPending = Files.write(restoredJournal.directory().resolve(pendingName), archivedPending)
            assertEquals(oldEdit, DatabaseJournal.read(restoredPending))
            val export = zip.getInputStream(zip.getEntry("database.sql")).reader().readText()
            withRestoreTarget { restored ->
                val restoredPrefix = restored.tablePrefix()
                sql(restored).use { conn ->
                    export.replace("`$prefix", "`$restoredPrefix").split(";\n")
                        .filter { it.isNotBlank() }.forEach { conn.execute(it) }
                    assertEquals(previousRows, tables.associateWith { conn.rows("SELECT * FROM $restoredPrefix$it") })
                    conn.query("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() " +
                        "AND TABLE_NAME = '${restoredPrefix}unrelated'") { assertEquals(0, it.getInt(1)) }
                }
                val database = MariaDbProfileStorage.open(restored).join()
                database.acquireWriterLease().join()
                database.verifyInstallation(UUID.fromString(installation), null).join()
                MariaDbLiveStorage(database, restoredJournal, 8, multiverseInventories.logger).use { live ->
                    assertEquals(oldEdit.names(), live.readPlayerNames().join())
                    assertTrue(restoredJournal.entries().isEmpty())
                }
            }
        }
    }

    @Test
    fun `seasonal reset rolls back earlier table deletes if a later delete fails`() {
        val installation = UUID.randomUUID()
        val scope = ProfileScope.of(WORLD, "current-season", first)
        MariaDbProfileStorage.initialize(settings).join().use { storage ->
            storage.verifyInstallation(installation, DatabaseState(emptyMap(), emptyMap(), emptyMap())).join()
            health(storage, scope, SURVIVAL, 11.0).join()
            storage.modifyGlobalProfile(first) { it.setLastWorld("current-season") }.join()
        }
        val prefix = settings.tablePrefix()
        sql().use { it.execute("""
            CREATE TRIGGER ${prefix}blocked_reset BEFORE DELETE ON ${prefix}global_profiles
            FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'fixture failed reset'
        """.trimIndent()) }
        val folder = multiverseInventories.dataFolder.toPath()
        val backups = folder.resolve("reset-backup")
        val journal = DatabaseJournal(folder.resolve("reset-journal"))
        val request = UUID.randomUUID()
        Files.createDirectories(backups)
        val archive = backups.resolve("before-seasonal-reset-$installation-$request.zip")
        Files.writeString(archive, "damaged archive")
        MariaDbProfileStorage.openForStartup(settings).join().use { storage ->
            storage.acquireWriterLease().join()
            val backupFailure = assertFailsWith<CompletionException> {
                storage.resetInstallation(installation, request, backups, journal) {}.join()
            }
            assertTrue(backupFailure.cause!!.message!!.contains("Could not create or verify"))
            assertEquals(11.0, storedHealth(storage, scope, SURVIVAL))
            assertEquals("current-season", storage.readGlobalProfile(first).join().orElseThrow().lastWorld)
            assertEquals("damaged archive", Files.readString(archive))
            Files.delete(archive)
            assertFailsWith<CompletionException> {
                storage.resetInstallation(installation, request, backups, journal) {}.join()
            }
            assertEquals(11.0, storedHealth(storage, scope, SURVIVAL))
            assertEquals("current-season", storage.readGlobalProfile(first).join().orElseThrow().lastWorld)
        }
        val backup = Files.list(backups).use { it.toList().single() }
        ZipFile(backup.toFile()).use { assertNotNull(it.getEntry("mariadb-active.id")) }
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

    private fun startMariaDb(
        historyEnabled: Boolean = false,
        legacySetup: Boolean = false,
        connection: MariaDbStorageSettings = settings,
        expectSuccess: Boolean = true,
        serverFactory: () -> MVServerMock = ::MVServerMock,
        prepare: (Path) -> Unit = {},
    ) {
        val config = YamlConfiguration.loadConfiguration(multiverseInventories.dataFolder.resolve(InventoriesConfig.CONFIG_FILENAME))
        MockBukkit.unmock()
        server = MockBukkit.mock(serverFactory())
        multiverseInventories = server.pluginManager.loadPlugin(MultiverseInventories::class.java) as MultiverseInventories
        val folder = multiverseInventories.dataFolder.toPath()
        Files.createDirectories(folder)
        prepare(folder)
        val root = "storage.mariadb"
        config.set("storage.type", "mariadb")
        config.set("$root.setup", if (legacySetup) "open" else null)
        config.set("$root.host", "127.0.0.1")
        config.set("$root.port", connection.port())
        config.set("$root.database", connection.database())
        config.set("$root.username", connection.username())
        config.set("$root.password", connection.password())
        config.set("$root.table-prefix", connection.tablePrefix())
        config.set("$root.verify-tls", false)
        config.set("$root.pool-size", 2)
        config.set("$root.queue-capacity", 2)
        config.set("history.enabled", historyEnabled)
        config.save(folder.resolve(InventoriesConfig.CONFIG_FILENAME).toFile())
        val library = folder.resolve("lib")
        Files.createDirectories(library)
        val driver = Path.of(Class.forName("org.mariadb.jdbc.Driver").protectionDomain.codeSource.location.toURI())
        if (!Files.exists(library.resolve(driver.fileName))) Files.copy(driver, library.resolve(driver.fileName))
        server.pluginManager.enablePlugin(multiverseInventories)
        if (expectSuccess) {
            assertTrue(multiverseInventories.storageRuntime?.usesMariaDb() == true, "MariaDB startup failed")
            serviceLocator = multiverseInventories.serviceLocator
        } else {
            assertNull(multiverseInventories.storageRuntime, "MariaDB startup should have failed")
        }
    }

    private fun stopAndCaptureData(): Map<String, ByteArray> {
        server.pluginManager.disablePlugin(multiverseInventories)
        val folder = multiverseInventories.dataFolder.toPath()
        return Files.walk(folder).use { paths ->
            paths.filter { Files.isRegularFile(it) }.toList()
                .associate { folder.relativize(it).toString() to Files.readAllBytes(it) }
        }
    }

    private fun restoreData(folder: Path, files: Map<String, ByteArray>) {
        files.forEach { (name, bytes) ->
            val target = folder.resolve(name)
            Files.createDirectories(target.parent)
            Files.write(target, bytes)
        }
    }

    private fun onlyBackup(folder: Path): Path = Files.list(folder.resolve("mariadb-backups")).use { it.toList().single() }

    private fun queueReset(admin: PlayerMock, clearAdvancements: Boolean = false): String {
        val option = if (clearAdvancements) " --clear-advancements" else ""
        assertTrue(server.dispatchCommand(admin, "inventorynexus storage reset$option"))
        val prompt = Regex("Run /inventorynexus confirm (\\d+) within 30 seconds\\.")
        val output = generateSequence { admin.nextComponentMessage() }
            .map(PlainTextComponentSerializer.plainText()::serialize).toList()
        assertTrue(output.any { "matching copies of Minecraft player data, InventoryNexus plugin data" in it })
        assertTrue(output.any { "automatic ZIP covers InventoryNexus tables, markers and pending writes only" in it })
        return assertNotNull(output.firstNotNullOfOrNull(prompt::matchEntire), output.toString()).groupValues[1]
    }

    class AdvancementServerMock : MVServerMock() {
        val root: Path get() = worldContainer.toPath().resolve("world")

        // ACF looks for the command map method on the concrete server class.
        override fun getCommandMap() = super.getCommandMap()

        fun getServer() = this

        fun getWorldPath(resource: LevelResource): Path {
            require(resource == LevelResource.ROOT)
            return root
        }
    }

    @Test
    fun `legacy name snapshots and ordered name changes replay without stealing aliases`() {
        val directory = multiverseInventories.dataFolder.toPath().resolve("name-journal")
        val journal = DatabaseJournal(directory)
        // The version-1 name section used the same length-prefixed strings and full replacement semantics.
        java.io.DataOutputStream(Files.newOutputStream(directory.resolve("00000000000000000001.pending"))).use { out ->
            out.writeInt(1)
            out.writeInt(0)
            out.writeInt(0)
            out.writeBoolean(true)
            out.writeInt(1)
            for (value in listOf(first.playerUUID.toString(), "VersionOne")) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                out.writeInt(bytes.size)
                out.write(bytes)
            }
        }
        val ordered = DatabaseJournal(directory)
        ordered.append(DatabaseState.Edit.names(mapOf(first.playerUUID to "Original", second.playerUUID to "Other")))
        ordered.append(DatabaseState.Edit.nameChanges(mapOf(first.playerUUID to "Renamed")))
        val db = MariaDbProfileStorage.initialize(settings).join()
        db.acquireWriterLease().join()
        MariaDbLiveStorage(db, journal, 8, multiverseInventories.logger).use { live ->
            assertEquals(mapOf(first.playerUUID to "Renamed", second.playerUUID to "Other"), live.readPlayerNames().join())
            val mapper = PlayerNamesMapper(live)
            mapper.loadMap()
            assertFailsWith<IllegalStateException> { mapper.observeName(second.playerUUID, "rENAMED") }
            assertFailsWith<CompletionException> { live.changePlayerNames(mapOf(second.playerUUID to "rENAMED")).join() }
            assertFailsWith<CompletionException> {
                db.apply(DatabaseState.Edit.nameChanges(mapOf(second.playerUUID to "RENAMED"))).join()
            }
            mapper.observeName(first.playerUUID, "FinalName")
            mapper.observeName(second.playerUUID, "Renamed")
            mapper.saveObservedNames().join()
            assertEquals(first.playerUUID, mapper.getKey("finalname").get().playerUUID)
            assertEquals(second.playerUUID, mapper.getKey("RENAMED").get().playerUUID)
        }
        MariaDbProfileStorage.open(settings).join().use { reopened ->
            assertEquals(mapOf(first.playerUUID to "FinalName", second.playerUUID to "Renamed"), reopened.readPlayerNames().join())
        }
        assertTrue(journal.entries().isEmpty())
    }

    private fun withRestoreTarget(restore: (MariaDbStorageSettings) -> Unit) {
        // Hosted CI grants access to one database, where a fresh prefix isolates the restored tables.
        val separateSchema = settings.username() == "root"
        val database = if (separateSchema) "${settings.tablePrefix()}restore" else settings.database()
        val prefix = if (separateSchema) settings.tablePrefix() else "${settings.tablePrefix()}restore_"
        val restored = MariaDbStorageSettings(settings.host(), settings.port(), database, settings.username(), settings.password(),
            prefix, false, 2, 0, 1200, 2, 12, Duration.ofSeconds(8))
        if (separateSchema) sql().use { it.execute("CREATE DATABASE $database") }
        try {
            restore(restored)
        } finally {
            if (separateSchema) sql().use { it.execute("DROP DATABASE $database") }
        }
    }

    private fun sql(connection: MariaDbStorageSettings = settings) = FixtureConnection(DriverManager.getConnection(
        "jdbc:mariadb://127.0.0.1:${connection.port()}/${connection.database()}?sslMode=disable", connection.username(), connection.password()))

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

        fun rows(sql: String): Set<List<String?>> = connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                val columns = (1..rows.metaData.columnCount).associateWith { rows.metaData.getColumnType(it) }
                val hex = HexFormat.of()
                buildSet {
                    while (rows.next()) add(columns.map { (index, type) ->
                        when (type) {
                            Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> rows.getBytes(index)?.let(hex::formatHex)
                            else -> rows.getString(index)
                        }
                    })
                }
            }
        }

        override fun close() = connection.close()
    }
}
