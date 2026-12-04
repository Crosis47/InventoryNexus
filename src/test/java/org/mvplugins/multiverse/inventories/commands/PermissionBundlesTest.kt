package org.mvplugins.multiverse.inventories.commands

import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PermissionBundlesTest : TestWithMockBukkit() {

    @Test
    fun `player bundle grants help group information and personal travel on opt-in`() {
        val player = server.addPlayer()
        player.isOp = false

        assertFalse(player.hasPermission("inventorynexus.default"))
        assertFalse(player.hasPermission("inventorynexus.lastlocation"))

        val grant = assertNotNull(player.addAttachment(multiverseInventories))
        grant.setPermission("inventorynexus.default", true)

        assertTrue(player.hasPermission("inventorynexus.help"))
        assertTrue(player.hasPermission("inventorynexus.info"))
        assertTrue(player.hasPermission("inventorynexus.list"))
        assertTrue(player.hasPermission("inventorynexus.lastlocation"))
        assertFalse(player.hasPermission("inventorynexus.admin"))
        assertFalse(player.hasPermission("inventorynexus.view"))
        assertFalse(player.hasPermission("inventorynexus.bypass.*"))
    }

    @Test
    fun `admin grant gives non-operators player and administrative commands without bypasses`() {
        val player = server.addPlayer()
        player.isOp = false

        assertFalse(player.hasPermission("inventorynexus.admin"))
        assertFalse(player.hasPermission("inventorynexus.history"))

        val grant = assertNotNull(player.addAttachment(multiverseInventories))
        grant.setPermission("inventorynexus.admin", true)

        assertTrue(player.hasPermission("inventorynexus.default"))
        assertTrue(player.hasPermission("inventorynexus.lastlocation"))
        assertTrue(player.hasPermission("inventorynexus.history"))
        assertTrue(player.hasPermission("inventorynexus.view.modify"))
        assertTrue(player.hasPermission("inventorynexus.bulkedit"))
        assertFalse(player.hasPermission("inventorynexus.bypass.*"))
    }

    @Test
    fun `operators receive the admin bundle by default`() {
        val player = server.addPlayer()
        player.isOp = true

        assertTrue(player.hasPermission("inventorynexus.admin"))
        assertTrue(player.hasPermission("inventorynexus.default"))
        assertFalse(player.hasPermission("inventorynexus.bypass.*"))
    }
}
