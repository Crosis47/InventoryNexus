package org.mvplugins.multiverse.inventories.profile

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GlobalProfileModifyCommandTest : TestWithMockBukkit() {
    private val data get() = serviceLocator.getService(ProfileDataSource::class.java)

    @Test
    fun `invalid property or value leaves selected profiles unchanged`() {
        val targets = seedProfiles()

        for (args in listOf("unknown value" to "unknown", "load-on-login maybe" to "maybe")) {
            confirm(args.first, targets)
            val output = awaitSummary()
            assertContains(output, "Successfully processed 0 targets.")
            for (target in targets) {
                assertTrue(output.any { it.contains("for ${target.playerName}.") && it.contains(args.second) }, output.toString())
                assertEquals("original", profile(target).lastWorld)
                assertFalse(profile(target).shouldLoadOnLogin())
            }
            assertFalse(output.any { it.startsWith("Storage failed") }, output.toString())
        }
    }

    @Test
    fun `stopping a confirmed edit reports the in-flight target and skips the rest`() {
        val targets = seedProfiles()
        val firstFile = multiverseInventories.dataFolder.resolve("players/${targets.first().playerUUID}.json")
        val release = CountDownLatch(1)
        val prior = serviceLocator.getService(AsyncFileIO::class.java).queueFileAction(firstFile) {
            check(release.await(10, TimeUnit.SECONDS))
        }
        try {
            confirm("last-world edited", targets)
            assertFalse(messages().any { it.startsWith("Bulk edit action completed") })
            multiverseInventories.bulkEditRunner.close()
            val output = messages()
            assertContains(output, "Successfully processed 0 targets.")
            assertContains(output, "2 targets were skipped because InventoryNexus stopped.")
            assertTrue(output.any { it.startsWith("Storage failed for 1 targets.") }, output.toString())
            assertTrue(output.any { it.startsWith("Failed to modify last-world for ${targets.first().playerName}.") })
        } finally {
            release.countDown()
            prior.join()
        }
        // Storage may finish a submitted write after the runner can no longer confirm it.
        assertEquals(listOf("edited", "original", "original"), targets.map { profile(it).lastWorld })
    }

    private fun seedProfiles() = (1..3).map {
        GlobalProfileKey.of(UUID.randomUUID(), "Metadata$it").also { key ->
            data.updateGlobalProfile(GlobalProfile(key.playerUUID, key.playerName, "original", false)).join()
        }
    }

    private fun profile(key: GlobalProfileKey) = data.getExistingGlobalProfile(key).join().get()

    private fun confirm(args: String, targets: List<GlobalProfileKey>) {
        val console = server.consoleSender
        assertTrue(server.dispatchCommand(console,
            "inventorynexus bulkedit globalprofile modify $args ${targets.joinToString(",") { it.playerName }}"))
        val prompt = Regex("Run /inventorynexus confirm (\\d+) within 30 seconds\\.")
        val output = messages()
        val code = assertNotNull(output.firstNotNullOfOrNull(prompt::matchEntire), output.toString()).groupValues[1]
        assertTrue(server.dispatchCommand(console, "inventorynexus confirm $code"))
    }

    private fun awaitSummary(): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val output = mutableListOf<String>()
        while (output.none { it.startsWith("Bulk edit action completed") }) {
            assertTrue(System.nanoTime() < deadline, output.toString())
            server.scheduler.performOneTick()
            output.addAll(messages())
            Thread.sleep(2)
        }
        return output
    }

    private fun messages() = generateSequence { server.consoleSender.nextComponentMessage() }
        .map(PlainTextComponentSerializer.plainText()::serialize).toList()
}
