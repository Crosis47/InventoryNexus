package org.mvplugins.multiverse.inventories.profile

import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.event.WriteOnlyShareHandlingEvent
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.share.Sharables
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import java.io.File
import org.mvplugins.multiverse.inventories.profile.group.GroupPolicyException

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

    @Test
    fun `Reload publishes explicit empty groups and keeps unloaded world names`() {
        val file = File(multiverseInventories.dataFolder, "groups.yml")
        file.writeText("groups: {existing: {worlds: [unloaded, world], shares: [all]}}\n")
        worldGroupManager.load().get()
        assertEquals(setOf("unloaded", "world"), worldGroupManager.getGroup("existing").configWorlds)
        assertEquals(setOf("world"), worldGroupManager.getGroup("existing").applicableWorlds)
        for (invalid in listOf("groups: [bad]", "groups: {missing: null}", "groups: {bad: {worlds: [42]}}",
            "groups: {bad: {worlds: ['r=[']}}", "groups: {bad: {spawn: {priority: unknown}}}",
            "groups: {owner: {worlds: [world]}, owner: {worlds: [unloaded]}}")) {
            file.writeText(invalid)
            assertTrue(worldGroupManager.load().isFailure)
            assertEquals(invalid, file.readText())
            assertEquals(listOf("existing"), worldGroupManager.groups.map { it.name })
        }
        file.writeText("groups: {}\n")
        worldGroupManager.load().get()
        assertTrue(worldGroupManager.groups.isEmpty())
    }

    @Test
    fun `API edits are detached until the inventory owner can change`() {
        val file = File(multiverseInventories.dataFolder, "groups.yml")
        file.writeText("groups: {owner: {worlds: [world], shares: [all]}}\n")
        worldGroupManager.load().get()
        val player = server.addPlayer("Owner")
        val draft = worldGroupManager.getGroupsForWorld(player.world.name).single()
        draft.configWorlds.clear()
        draft.shares.clear()
        draft.recalculateApplicableWorlds()
        draft.recalculateApplicableShares()
        assertTrue(worldGroupManager.getGroup("owner").isSharing(Sharables.INVENTORY))
        val original = file.readText()
        assertFailsWith<GroupPolicyException> { worldGroupManager.updateGroup(draft) }
        assertFailsWith<GroupPolicyException> { worldGroupManager.removeGroup(draft) }
        assertEquals(original, file.readText())
        assertEquals(setOf("world"), worldGroupManager.getGroup("owner").configWorlds)
    }

    @Test
    fun `A vetoed quit save keeps the previous owner until a successful quit`() {
        val file = File(multiverseInventories.dataFolder, "groups.yml")
        file.writeText("groups: {owner: {worlds: [world], shares: [all]}}\n")
        worldGroupManager.load().get()
        val player = server.addPlayer("Owner")
        val veto = object : Listener {
            @EventHandler
            fun onSave(event: WriteOnlyShareHandlingEvent) {
                event.isCancelled = true
            }
        }
        server.pluginManager.registerEvents(veto, multiverseInventories)
        assertTrue(player.disconnect())
        file.writeText("groups: {}\n")
        assertTrue(worldGroupManager.load().isFailure)
        assertEquals("owner", worldGroupManager.getGroupsForWorld("world").single().name)
        HandlerList.unregisterAll(veto)
        assertTrue(player.reconnect())
        assertTrue(player.disconnect())
        serviceLocator.getService(PlayerInventoryCheckpoints::class.java).drainQuitSaves().join()
        assertTrue(worldGroupManager.load().isSuccess)
        assertTrue(worldGroupManager.groups.isEmpty())
    }
}
