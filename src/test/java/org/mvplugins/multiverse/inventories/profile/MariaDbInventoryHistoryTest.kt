package org.mvplugins.multiverse.inventories.profile

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mvplugins.multiverse.inventories.history.HistoryStore
import org.mvplugins.multiverse.inventories.history.HistoryTrigger
import java.sql.DriverManager
import java.sql.Statement
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@EnabledIfEnvironmentVariable(named = "INVENTORYNEXUS_TEST_MARIADB_PORT", matches = "[0-9]+")
class MariaDbInventoryHistoryTest {

    private val settings = MariaDbStorageSettings("127.0.0.1", System.getenv("INVENTORYNEXUS_TEST_MARIADB_PORT").toInt(),
        System.getenv("INVENTORYNEXUS_TEST_MARIADB_DATABASE"), System.getenv("INVENTORYNEXUS_TEST_MARIADB_USERNAME"),
        System.getenv("INVENTORYNEXUS_TEST_MARIADB_PASSWORD"), "hist_${UUID.randomUUID().toString().take(8)}_",
        false, 2, 0, 1200, 2, 12, Duration.ofSeconds(8))
    private val owner = UUID.randomUUID()

    @Test
    fun `history skips all unchanged captures and keeps a return to earlier contents`() {
        val capture = capture(10, "survival", 12, HistoryTrigger.PERIODIC)
        var firstId = 0L
        var lastId = 0L
        withHistory { history ->
            firstId = history.record(capture).join().orElseThrow()
            for (trigger in HistoryTrigger.entries.filter { it != HistoryTrigger.PRE_RESTORE }) {
                assertTrue(history.record(capture(11, "survival", 12, trigger)).join().isEmpty)
            }
            val changed = history.record(capture(12, "survival", 13, HistoryTrigger.DEATH)).join().orElseThrow()
            lastId = history.record(capture(13, "survival", 12, HistoryTrigger.MANUAL)).join().orElseThrow()
            val entries = history.list(owner, 10).join()
            assertEquals(listOf(lastId, changed, firstId), entries.map { it.id() })
            assertEquals(listOf(changed), history.list(owner, 1, 1).join().map { it.id() })
            assertEquals(HistoryTrigger.DEATH, entries[1].trigger())
            assertEquals(history.find(firstId).join().orElseThrow().hash(), history.find(lastId).join().orElseThrow().hash())
            assertEquals(2, rowCount("history_payloads"))
        }
        MariaDbProfileStorage.open(settings).join().use { database ->
            database.acquireWriterLease().join()
            MariaDbInventoryHistory(database, settings.tablePrefix()).use { reopened ->
                reopened.initialize().join()
                assertTrue(reopened.record(capture(14, "survival", 12, HistoryTrigger.DISCONNECT)).join().isEmpty)
                val snapshot = reopened.find(lastId).join().orElseThrow()
                assertEquals(1, snapshot.formatVersion())
                assertEquals(5019, snapshot.dataVersion())
                assertContentEquals(capture.payload(), snapshot.payload())
            }
        }
    }

    @Test
    fun `pre restore snapshots get a fresh visible ID even when the contents match the last capture`() = withHistory { history ->
        val regular = history.record(capture(10, "survival", 9)).join().orElseThrow()
        val backup = history.record(capture(11, "survival", 9, HistoryTrigger.PRE_RESTORE)).join().orElseThrow()
        assertTrue(history.record(capture(12, "survival", 9, HistoryTrigger.ADMIN_EDIT)).join().isEmpty)
        assertEquals(listOf(backup, regular), history.list(owner, 10).join().map { it.id() })
        assertEquals(HistoryTrigger.PRE_RESTORE, history.find(backup).join().orElseThrow().entry().trigger())
        assertEquals(1, rowCount("history_payloads"))
    }

    @Test
    fun `old duplicates and Spectator rows are filtered before pagination while direct IDs stay readable`() = withHistory { history ->
        val survival = """{"INVENTORY":[["GROUP","survival","SURVIVAL"]]}"""
        val creative = """{"INVENTORY":[["GROUP","survival","CREATIVE"]]}"""
        val first = history.record(capture(10, survival, 1)).join().orElseThrow()
        val other = history.record(capture(11, creative, 1)).join().orElseThrow()
        val duplicate = copyLegacyRow(first, 12)
        copyLegacyRow(first, 12)
        val spectator = copyLegacyRow(first, 13, "SPECTATOR")
        val newest = history.record(capture(14, survival, 2)).join().orElseThrow()

        val layouts = history.listLayouts(owner).join().associate { it.owners() to it.stream() }
        assertEquals(listOf(newest, other, first), history.list(owner, 10).join().map { it.id() })
        val streams = setOf(layouts.getValue(survival))
        assertEquals(listOf(newest), history.listInLayouts(owner, streams, 1, 0).join().map { it.id() })
        assertEquals(listOf(first), history.listInLayouts(owner, streams, 1, 1).join().map { it.id() })
        assertTrue(history.listInLayouts(owner, streams, 1, 2).join().isEmpty())
        assertEquals(duplicate, history.find(duplicate).join().orElseThrow().entry().id())
        assertEquals("SPECTATOR", history.find(spectator).join().orElseThrow().entry().mode())
        assertEquals(12L, history.findAtOrBefore(owner, Instant.ofEpochMilli(13)).join().orElseThrow().entry().capturedAt().toEpochMilli())
    }

    @Test
    fun `time lookup never selects a newer snapshot and breaks millisecond ties by ID`() = withHistory { history ->
        history.record(capture(10, "survival", 1)).join()
        history.record(capture(20, "survival", 2)).join()
        val tied = history.record(capture(20, "survival", 3)).join().orElseThrow()
        history.record(capture(30, "survival", 4)).join()
        val other = UUID.randomUUID()
        val otherId = history.record(capture(25, "survival", 5, player = other)).join().orElseThrow()

        assertTrue(history.findAtOrBefore(owner, Instant.ofEpochMilli(9)).join().isEmpty)
        for (cutoff in listOf(20L, 29L)) {
            val snapshot = history.findAtOrBefore(owner, Instant.ofEpochMilli(cutoff)).join().orElseThrow()
            assertEquals(tied, snapshot.entry().id())
            assertContentEquals(byteArrayOf(3), snapshot.payload())
        }
        assertEquals(otherId, history.findAtOrBefore(other, Instant.ofEpochMilli(29)).join().orElseThrow().entry().id())
    }

    @Test
    fun `a later identical snapshot cannot suppress an earlier capture`() = withHistory { history ->
        history.record(capture(20, "survival", 1)).join().orElseThrow()
        val earlier = history.record(capture(10, "survival", 1)).join().orElseThrow()
        assertEquals(earlier, history.findAtOrBefore(owner, Instant.ofEpochMilli(15)).join().orElseThrow().entry().id())
        assertEquals(listOf(earlier), history.list(owner, 10).join().map { it.id() })
    }

    @Test
    fun `browser lists each player once and pages only snapshots from selected layouts`() = withHistory { history ->
        val survival = """{"INVENTORY":[["GROUP","survival","SURVIVAL"]]}"""
        val creative = """{"INVENTORY":[["GROUP","survival","CREATIVE"]]}"""
        val another = UUID.randomUUID()
        val first = history.record(capture(10, survival, 1, name = "PreviousName")).join().orElseThrow()
        history.record(capture(20, creative, 2, name = "Browser")).join()
        val latest = history.record(capture(20, survival, 3, name = "BrowserNow")).join().orElseThrow()
        history.record(capture(30, survival, 4, player = another, name = "Alex")).join()

        assertEquals(listOf("Alex"), history.listPlayers(1, 0).join().map { it.name() })
        assertEquals(listOf(HistoryStore.PlayerEntry(owner, "BrowserNow")), history.listPlayers(2, 1).join())
        val layouts = history.listLayouts(owner).join().associate { it.owners() to it.stream() }
        assertEquals(setOf(survival, creative), layouts.keys)
        val streams = setOf(layouts.getValue(survival))
        assertEquals(listOf(latest, first), history.listInLayouts(owner, streams, 5, 0).join().map { it.id() })
        assertEquals(listOf(first), history.listInLayouts(owner, streams, 1, 1).join().map { it.id() })
        assertTrue(history.listInLayouts(owner, emptySet(), 5, 0).join().isEmpty())
    }

    @Test
    fun `retention leaves one boundary snapshot per owner and only removes unreferenced payloads`() = withHistory { history ->
        val abandoned = history.record(capture(10, "survival", 1)).join().orElseThrow()
        val olderShared = history.record(capture(20, "survival", 2)).join().orElseThrow()
        val boundary = history.record(capture(30, "survival", 3)).join().orElseThrow()
        val recent = history.record(capture(50, "survival", 4)).join().orElseThrow()
        val sharedOtherScope = history.record(capture(20, "creative", 2)).join().orElseThrow()
        val oldHash = history.find(abandoned).join().orElseThrow().hash()
        val sharedHash = history.find(olderShared).join().orElseThrow().hash()
        assertNotEquals(oldHash, sharedHash)

        assertFalse(history.cleanBefore(Instant.ofEpochMilli(40)).join())

        assertEquals(listOf(recent, boundary, sharedOtherScope), history.list(owner, 10).join().map { it.id() })
        assertTrue(history.find(abandoned).join().isEmpty)
        assertTrue(history.find(olderShared).join().isEmpty)
        assertEquals(sharedHash, history.find(sharedOtherScope).join().orElseThrow().hash())
        assertEquals(3, rowCount("history_payloads"))
    }

    @Test
    fun `cleanup removes expired rows in bounded batches while keeping an unchanged inventory recoverable`() = withHistory { history ->
        val count = MariaDbInventoryHistory.CLEANUP_BATCH + 2
        repeat(count) { index -> history.record(capture(index.toLong(), "persistent", (index % 2 + 1).toByte())).join() }
        val cutoff = Instant.ofEpochMilli(200)
        assertTrue(history.cleanBefore(cutoff).join())
        assertEquals(2, rowCount("history_snapshots"))
        assertFalse(history.cleanBefore(cutoff).join())
        assertEquals(1, rowCount("history_snapshots"))
        assertEquals(1, rowCount("history_payloads"))
        assertTrue(history.record(capture(201, "persistent", 2, HistoryTrigger.PERIODIC)).join().isEmpty)
    }

    private fun capture(time: Long, scope: String, value: Byte, trigger: HistoryTrigger = HistoryTrigger.MANUAL,
                        player: UUID = owner, name: String = "HistoryTest") =
        HistoryStore.Capture(player, name, "world", "SURVIVAL", scope, Instant.ofEpochMilli(time),
            trigger, 1, 5019, 1, byteArrayOf(value))

    private fun withHistory(test: (MariaDbInventoryHistory) -> Unit) {
        MariaDbProfileStorage.initialize(settings).join().use { database ->
            database.acquireWriterLease().join()
            MariaDbInventoryHistory(database, settings.tablePrefix()).use { history ->
                history.initialize().join()
                test(history)
            }
        }
    }

    private fun copyLegacyRow(id: Long, time: Long, mode: String = "SURVIVAL"): Long =
        DriverManager.getConnection("jdbc:mariadb://127.0.0.1:${settings.port()}/${settings.database()}?sslMode=disable",
            settings.username(), settings.password()).use { connection ->
            val table = settings.tablePrefix() + "history_snapshots"
            connection.prepareStatement("""
                INSERT INTO $table (player_uuid, player_name, world_name, game_mode, stream_hash, owners,
                    captured_ms, trigger_name, occupied_slots, payload_hash)
                SELECT player_uuid, player_name, world_name, ?, stream_hash, owners, ?, trigger_name, occupied_slots, payload_hash
                FROM $table WHERE id = ?
            """.trimIndent(), Statement.RETURN_GENERATED_KEYS).use { insert ->
                insert.setString(1, mode)
                insert.setLong(2, time)
                insert.setLong(3, id)
                assertEquals(1, insert.executeUpdate())
                insert.generatedKeys.use { keys -> assertTrue(keys.next()); keys.getLong(1) }
            }
        }

    private fun rowCount(table: String): Int = DriverManager.getConnection(
        "jdbc:mariadb://127.0.0.1:${settings.port()}/${settings.database()}?sslMode=disable",
        settings.username(), settings.password()).use { connection ->
        connection.prepareStatement("SELECT COUNT(*) FROM ${settings.tablePrefix()}$table").use { query ->
            query.executeQuery().use { assertTrue(it.next()); it.getInt(1) }
        }
    }
}
