package org.mvplugins.multiverse.inventories.profile

import com.dumptruckman.minecraft.util.Logging
import org.bukkit.Bukkit
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.share.Sharables
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorldGroupManagerTest : TestWithMockBukkit() {

    private lateinit var worldGroupManager: WorldGroupManager

    @BeforeTest
    fun setUp() {
        worldGroupManager =
            serviceLocator.getActiveService(WorldGroupManager::class.java).takeIf { it != null } ?: run {
                throw IllegalStateException("WorldGroupManager is not available as a service")
            }

        server.addSimpleWorld("world")
        server.addSimpleWorld("world_nether")
        server.addSimpleWorld("world_the_end")
    }

    @Test
    fun `First run creates default group`() {
        writeResourceToConfigFile("/group/empty.yml", "groups.yml")
        assertTrue(worldGroupManager.load().isSuccess)
        worldGroupManager.createDefaultGroup()
        assertEquals("default", worldGroupManager.defaultGroup.name)
        assertEquals(setOf("world", "world_nether", "world_the_end"), worldGroupManager.defaultGroup.configWorlds)
        assertConfigEquals("/group/default_group.yml", "groups.yml")
    }

    @Test
    fun `Create a new group`() {
        val group = worldGroupManager.newEmptyGroup("test")
        group.addWorld("test1")
        group.addWorld("test2")
        group.shares.setSharing(Sharables.ALL_INVENTORY, true)
        worldGroupManager.updateGroup(group)
        assertConfigEquals("/group/test_group.yml", "groups.yml")
    }

    @Test
    fun `Create a new group with wildcard`() {
        val group = worldGroupManager.newEmptyGroup("test")
        group.addWorld("world")
        group.addWorld("world_*")
        worldGroupManager.updateGroup(group)
        assertEquals(setOf("world", "world_nether", "world_the_end"), group.applicableWorlds)
    }

    @Test
    fun `Create a new group with regex`() {
        val group = worldGroupManager.newEmptyGroup("test")
        group.addWorld("r=^world[\\w]*")
        worldGroupManager.updateGroup(group)
        assertEquals(setOf("world", "world_nether", "world_the_end"), group.applicableWorlds)
    }

    @Test
    fun `Create a new group without worlds`() {
        val group = worldGroupManager.newEmptyGroup("test")
        worldGroupManager.updateGroup(group)
        assertEquals(emptySet(), group.applicableWorlds)
    }
}
