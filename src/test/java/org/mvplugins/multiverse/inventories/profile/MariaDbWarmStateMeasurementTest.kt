package org.mvplugins.multiverse.inventories.profile

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.Random
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals

@EnabledIfEnvironmentVariable(named = "INVENTORYNEXUS_MEASURE_STORAGE", matches = "1")
class MariaDbWarmStateMeasurementTest : TestWithMockBukkit() {
    @Test
    fun `measure warmed profiles and one ordinary name observation`() {
        for (players in listOf(500, 5000)) {
            measure(players, 6)
            measure(players, 96)
        }
    }

    private fun measure(players: Int, scopes: Int) {
        fun env(name: String) = requireNotNull(System.getenv("INVENTORYNEXUS_TEST_MARIADB_" + name))
        val prefix = "in_measure_${UUID.randomUUID().toString().take(8)}_"
        val settings = MariaDbStorageSettings("127.0.0.1", env("PORT").toInt(), env("DATABASE"),
            env("USERNAME"), env("PASSWORD"), prefix, false, 3, 0, 3000, 20, 32, Duration.ofSeconds(30))
        val database = MariaDbProfileStorage.initialize(settings).join()
        database.acquireWriterLease().join()
        seed(database, players, scopes)
        val directory = multiverseInventories.dataFolder.toPath().resolve(prefix)
        val journal = DatabaseJournal(directory)
        val before = usedHeap()
        val started = System.nanoTime()
        MariaDbLiveStorage(database, journal, 32, Logger.getAnonymousLogger()).use { live ->
            if (scopes != 6) {
                measureDiscovery(live, players * 6, scopes)
                return
            }
            val mapper = PlayerNamesMapper(live)
            mapper.loadMap()
            val startupMs = elapsed(started)
            val retained = usedHeap() - before
            assertEquals(players, mapper.keys.size)
            measureDiscovery(live, players * 6, scopes)
            val url = "jdbc:mariadb://127.0.0.1:${env("PORT")}/${env("DATABASE")}?sslMode=disable"
            DriverManager.getConnection(url, env("USERNAME"), env("PASSWORD")).use { connection ->
                connection.createStatement().use { sql ->
                    val names = prefix + "player_names"
                    val counter = prefix + "name_count"
                    sql.execute("CREATE TABLE $counter (edits INT NOT NULL)")
                    sql.execute("INSERT INTO $counter VALUES (0)")
                    for (action in listOf("INSERT", "UPDATE", "DELETE")) {
                        sql.execute("CREATE TRIGGER ${prefix}count_$action AFTER $action ON $names FOR EACH ROW UPDATE $counter SET edits = edits + 1")
                    }
                    sql.execute("LOCK TABLES $names WRITE, $counter WRITE")
                    val bytes: Long
                    try {
                        mapper.observeName(UUID(4, 0), "Measure00000A")
                        mapper.saveObservedNames().join()
                        bytes = Files.size(journal.entries().single())
                    } finally {
                        sql.execute("UNLOCK TABLES")
                    }
                    waitForFlush(journal)
                    val rows = sql.executeQuery("SELECT edits FROM $counter").use { it.next(); it.getInt(1) }
                    val latencies = (1..7).map { i ->
                        val start = System.nanoTime()
                        mapper.observeName(UUID(4, 0), "Measure00000$i")
                        mapper.saveObservedNames().join()
                        waitForFlush(journal)
                        elapsed(start)
                    }.sorted()
                    println("WARM players=$players profiles=${players * 6} startupMs=$startupMs retainedBytes=$retained journalBytes=$bytes sqlRows=$rows renameMedianMs=${latencies[3]}")
                }
            }
        }
    }

    private fun measureDiscovery(live: MariaDbLiveStorage, rows: Int, scopes: Int) {
        val player = GlobalProfileKey.of(UUID(4, 0), "Measure00000")
        var legacyScans = 0
        fun legacy(): Map<ProfileScope, List<String>> = buildMap {
            for (type in listOf(ContainerType.GROUP, ContainerType.WORLD)) {
                legacyScans++
                for (name in live.listContainers(type).join()) {
                    val scope = ProfileScope.of(type, name, player)
                    legacyScans++
                    val types = live.listProfileTypes(scope).join()
                    if (types.isNotEmpty()) put(scope, types)
                }
            }
        }
        fun batch() = live.listStoredProfiles(player).join()
        val expected = legacy()
        assertEquals(6, expected.size)
        assertEquals(scopes + 2, legacyScans)
        assertEquals(expected, batch())
        repeat(7) { legacy(); batch() }
        val before = mutableListOf<Double>()
        val after = mutableListOf<Double>()
        fun timeLegacy() {
            val start = System.nanoTime()
            val result = legacy()
            before += elapsed(start)
            assertEquals(expected, result)
        }
        fun timeBatch() {
            val start = System.nanoTime()
            val result = batch()
            after += elapsed(start)
            assertEquals(expected, result)
        }
        repeat(15) { sample ->
            if (sample % 2 == 0) {
                timeLegacy()
                timeBatch()
            } else {
                timeBatch()
                timeLegacy()
            }
        }
        // Each called legacy discovery method traverses every key. The batch has one key traversal.
        println("DISCOVERY rows=$rows scopes=$scopes legacyScans=${scopes + 2} batchScans=1 " +
            "legacyVisits=${rows * (scopes + 2)} batchVisits=$rows " +
            "legacyMedianMs=${before.sorted()[7]} batchMedianMs=${after.sorted()[7]}")
    }

    private fun seed(database: MariaDbProfileStorage, players: Int, scopes: Int) {
        val random = Random(922)
        (0 until players).chunked(100).forEach { chunk ->
            val names = chunk.associate { UUID(4, it.toLong()) to "Measure%05d".format(it) }
            val profiles = chunk.flatMap { index ->
                (0 until 6).map { scope ->
                    val container = (index * 6 + scope) % scopes
                    val payload = ByteArray(768 * (1 + (index + scope) % 5)).also(random::nextBytes)
                    val row = PlayerProfileJsonSerializer.encodeRecord(mapOf("stats" to mapOf("hp" to "20.0"),
                        "inventory_fixture" to Base64.getEncoder().encodeToString(payload)))
                    val type = if (container % 2 == 0) ContainerType.WORLD else ContainerType.GROUP
                    DatabaseState.ProfileEdit(DatabaseState.Key(UUID(4, index.toLong()), type,
                        "scope$container", "SURVIVAL"), row)
                }
            }
            val globals = names.map { (id, name) ->
                DatabaseState.GlobalEdit(id, GlobalProfile.Snapshot(id, name, "world0", false, ""))
            }
            database.apply(DatabaseState.Edit(profiles, globals, null)).join()
        }
        database.writePlayerNames((0 until players).associate { UUID(4, it.toLong()) to "Measure%05d".format(it) }).join()
    }

    private fun waitForFlush(journal: DatabaseJournal) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        while (journal.entries().isNotEmpty()) {
            check(System.nanoTime() < deadline) { "Journal did not drain" }
            Thread.sleep(1)
        }
    }

    private fun usedHeap(): Long {
        repeat(3) { System.gc(); Thread.sleep(60) }
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()
    }

    private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000.0
}
