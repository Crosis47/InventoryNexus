package org.mvplugins.multiverse.inventories.commands

import net.kyori.adventure.text.Component
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LastLocationCommandTest : TestWithMockBukkit() {

    @Test
    fun `Targeting the current world leaves the player in place`() {
        val world = server.addSimpleWorld("survival")
        val player = server.addPlayer()
        player.isOp = true
        val origin = world.spawnLocation.clone().add(10.0, 0.0, 10.0)
        assertNotEquals(world.spawnLocation, origin)
        assertTrue(player.teleport(origin))

        assertTrue(server.dispatchCommand(player, "in lastlocation survival"))

        assertEquals(Component.text("You are already in survival."), player.nextComponentMessage())
        assertLocationEquals(origin, player.location)
    }
}
