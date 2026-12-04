package org.mvplugins.multiverse.inventories.profile

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MariaDbStorageSettingsTest {

    @Test
    fun `the prefix can be empty or a valid SQL identifier fragment`() {
        assertEquals("", settings("").tablePrefix())
        assertEquals("in_", settings("in_").tablePrefix())
        assertFailsWith<IllegalArgumentException> { settings("has-hyphen") }
        assertFailsWith<IllegalArgumentException> { settings(" ") }
    }

    private fun settings(prefix: String) = MariaDbStorageSettings(
        "localhost", 3306, "inventorynexus", "inventorynexus", "", prefix,
        true, 4, 0, 5000, 5, 256, Duration.ofSeconds(30))
}
