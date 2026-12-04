package org.mvplugins.multiverse.inventories.commands

import co.aikar.commands.InvalidCommandArgument
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HistoryCommandTimeTest {

    @Test
    fun `time selectors resolve relative to one instant or a supplied offset`() {
        val now = Instant.parse("2026-12-03T18:00:00Z")
        val selectors = mapOf(
            "30s" to "2026-12-03T17:59:30Z",
            "15m" to "2026-12-03T17:45:00Z",
            "2H" to "2026-12-03T16:00:00Z",
            "1d" to "2026-12-02T18:00:00Z",
            "2026-12-03T12:00:00-05:00" to "2026-12-03T17:00:00Z"
        )
        selectors.forEach { (selector, expected) ->
            assertEquals(Instant.parse(expected), HistoryCommand.parseCutoff(selector, now))
        }
    }

    @Test
    fun `bad or overflowing times report a command error`() {
        val now = Instant.EPOCH
        for (selector in listOf("2026-12-03", "-5m", "2w", "9223372036854775807d", "+999999999-12-31T00:00:00Z")) {
            assertFailsWith<InvalidCommandArgument>(selector) { HistoryCommand.parseCutoff(selector, now) }
        }
    }
}
