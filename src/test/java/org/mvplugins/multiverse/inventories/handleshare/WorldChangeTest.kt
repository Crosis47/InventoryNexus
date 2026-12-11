package org.mvplugins.multiverse.inventories.handleshare

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.event.WorldChangeShareHandlingEvent
import org.mvplugins.multiverse.inventories.history.HistoryTrigger
import org.mvplugins.multiverse.inventories.history.RecordingHistory
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.view.InventoryCommands
import kotlin.test.*

class WorldChangeTest : TestWithMockBukkit() {

    private lateinit var inventoriesConfig: InventoriesConfig

    @Test
    fun `world veto retains the source owner through quit`() {
        val player = server.addPlayer("WorldVeto")
        val from = player.world
        val to = server.getWorld("ungrouped")!!
        val checkpoints = serviceLocator.getService(PlayerInventoryCheckpoints::class.java)
        val profiles = serviceLocator.getService(ProfileDataSource::class.java)
        val outgoing = ProfileKey.of(ContainerType.GROUP, "group1", ProfileTypes.SURVIVAL, player)
        val destination = ProfileKey.of(ContainerType.WORLD, to.name, ProfileTypes.SURVIVAL, player)
        val destinationItem = ItemStack.of(Material.HOPPER, 2)
        val sourceItem = ItemStack.of(Material.EMERALD, 7)
        assertTrue(player.teleport(to.spawnLocation))
        player.inventory.setItem(0, destinationItem)
        assertTrue(player.teleport(from.spawnLocation))

        val history = RecordingHistory(serviceLocator)
        val viewer = server.addPlayer("Restorer")
        viewer.addAttachment(multiverseInventories, "inventorynexus.history", true)
        viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        var vetoed = true
        val listener = object : Listener {
            @EventHandler
            fun veto(event: WorldChangeShareHandlingEvent) {
                if (event.toWorld == to.name) event.isCancelled = vetoed
            }
        }
        server.pluginManager.registerEvents(listener, multiverseInventories)
        player.inventory.setItem(0, sourceItem)
        assertTrue(player.teleport(to.spawnLocation))
        assertEquals(to, player.world)
        assertEquals(from.name, checkpoints.savedOwner(player).orElseThrow().world())
        val retained = history.capture(player, HistoryTrigger.PERIODIC)
        assertEquals(from.name, retained.entry().world())
        assertEquals(sourceItem, history.item(retained))
        assertEquals(listOf(listOf("GROUP", "group1", "SURVIVAL")), history.owners(retained)["INVENTORY"])
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(retained, player))
        assertEquals(from.name, history.history.compareWithCurrent(retained, player).world())

        player.gameMode = GameMode.CREATIVE
        assertEquals(from.name, checkpoints.activeOwner(player).world())
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(retained, player))
        player.gameMode = GameMode.SURVIVAL

        vetoed = false
        assertTrue(player.teleport(from.spawnLocation))
        player.inventory.setItem(0, sourceItem.asQuantity(8))
        assertTrue(player.teleport(to.spawnLocation))
        val departed = history.latest(player, HistoryTrigger.WORLD_CHANGE)
        assertEquals(from.name, departed.entry().world())
        assertEquals(retained.entry().owners(), departed.entry().owners())
        assertEquals(8, history.item(departed)?.amount)
        assertEquals(destinationItem, player.inventory.getItem(0))
        val arrived = history.capture(player)
        assertEquals(to.name, arrived.entry().world())
        assertEquals(destinationItem, history.item(arrived))
        assertFailsWith<IllegalArgumentException> { history.history.compareToCurrent(retained, player) }
        history.assertDestinationRestoreRefused(viewer, retained)

        assertTrue(player.teleport(from.spawnLocation))
        vetoed = true
        assertTrue(player.teleport(to.spawnLocation))
        player.inventory.setItem(0, sourceItem.asQuantity(9))
        assertTrue(player.disconnect())
        checkpoints.drainQuitSaves().join()

        val disconnect = history.latest(player, HistoryTrigger.DISCONNECT)
        assertEquals(from.name, disconnect.entry().world())
        assertEquals(retained.entry().owners(), disconnect.entry().owners())
        assertEquals(sourceItem.asQuantity(9), history.item(disconnect))
        assertEquals(sourceItem.asQuantity(9), profiles.findPlayerProfile(outgoing).join().orElseThrow()
            .get(Sharables.INVENTORY)[0])
        assertEquals(destinationItem, profiles.findPlayerProfile(destination).join().orElseThrow()
            .get(Sharables.INVENTORY)[0])
    }

    @Test
    fun `history keeps mixed routes and omits inventory and cursor when a group read is bypassed`() {
        inventoriesConfig.setEnableBypassPermissions(true).get()
        val player = server.addPlayer("Bypass")
        val ungrouped = server.getWorld("ungrouped")!!
        val world = server.getWorld("world1")!!
        assertTrue(player.teleport(world.spawnLocation))
        val history = RecordingHistory(serviceLocator)
        val cursor = ItemStack.of(Material.DIAMOND)
        player.inventory.helmet = ItemStack.of(Material.IRON_HELMET)
        player.setItemOnCursor(cursor)
        val mixed = history.capture(player)
        val owners = history.owners(mixed)
        assertEquals(listOf(listOf("GROUP", "group1", "SURVIVAL")), owners["INVENTORY"])
        assertEquals(owners["INVENTORY"], owners["CURSOR"])
        assertEquals(listOf(listOf("WORLD", world.name, "SURVIVAL")), owners["ARMOR"])
        assertEquals(listOf(listOf("GROUP", "group3", "SURVIVAL")), owners["OFF_HAND"])
        assertEquals(cursor, history.item(mixed, "CURSOR"))
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(mixed, player))
        player.setItemOnCursor(null)
        assertTrue(player.teleport(ungrouped.spawnLocation))

        val permission = player.addAttachment(multiverseInventories, "inventorynexus.bypass.group.group1", true)
        assertTrue(player.teleport(world.spawnLocation))
        player.inventory.setItem(0, ItemStack.of(Material.ROTTEN_FLESH))
        player.setItemOnCursor(cursor)
        player.addAttachment(multiverseInventories, "inventorynexus.history", true)
        assertTrue(server.dispatchCommand(player, "inventorynexus history capture Bypass"))
        server.scheduler.performOneTick()
        val bypassed = history.latest(player, HistoryTrigger.MANUAL)
        assertTrue(generateSequence(player::nextMessage).any {
            it == "Saved inventory snapshot #${bypassed.entry().id()} for Bypass."
        })
        assertFalse("INVENTORY" in history.owners(bypassed))
        assertFalse("CURSOR" in history.owners(bypassed))
        assertNull(history.item(bypassed))
        assertNull(history.item(bypassed, "CURSOR"))
        assertEquals(owners["ARMOR"], history.owners(bypassed)["ARMOR"])
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(bypassed, player))

        permission.remove()
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(bypassed, player))
        player.setItemOnCursor(null)
        assertTrue(player.teleport(ungrouped.spawnLocation))
        assertTrue(player.teleport(world.spawnLocation))
        val reapplied = history.capture(player)
        assertEquals(owners, history.owners(reapplied))
    }

    @BeforeTest
    fun setUp() {
        inventoriesConfig = serviceLocator.getActiveService(InventoriesConfig::class.java).takeIf { it != null } ?: run {
            throw IllegalStateException("InventoriesConfig is not available as a service")
        }

        writeResourceToConfigFile("/gameplay/world_change_groups.yml", "groups.yml")
        multiverseInventories.reloadConfig()

        server.addSimpleWorld("world1")
        server.addSimpleWorld("world2")
        server.addSimpleWorld("world3")
        server.addSimpleWorld("world4")
        server.addSimpleWorld("ungrouped")
        server.addSimpleWorld("default")
    }

    @Test
    fun `World change between groups`() {
        val player = server.addPlayer("Benji_0224")
        server.getWorld("world1")?.let { player.teleport(it.spawnLocation) }
        val stack = ItemStack.of(Material.STONE_BRICKS, 64)
        player.inventory.setItem(0, stack)
        player.health = 5.5
        player.totalExperience = 10

        server.getWorld("world2")?.let { player.teleport(it.spawnLocation) }
        assertEquals(stack, player.inventory.getItem(0))
        assertEquals(5.5, player.health)
        assertEquals(10, player.totalExperience)

        server.getWorld("world4")?.let { player.teleport(it.spawnLocation) }
        assertNotEquals(stack, player.inventory.getItem(0))
        assertNotEquals(5.5, player.health)
        assertEquals(player.totalExperience, 0)

        server.getWorld("world2")?.let { player.teleport(it.spawnLocation) }
        assertEquals(stack, player.inventory.getItem(0))
        assertEquals(5.5, player.health)
        assertEquals(player.totalExperience, 0)
    }

    @Test
    fun `World change between group and ungrouped worlds`() {
        val player = server.addPlayer("Benji_0224")

        server.getWorld("world3")?.let { player.teleport(it.spawnLocation) }
        val stack = ItemStack.of(Material.STONE_BRICKS, 64)
        player.inventory.setItem(0, stack)
        player.health = 5.5
        player.totalExperience = 10

        server.getWorld("ungrouped")?.let { player.teleport(it.spawnLocation) }
        assertEquals(ItemStack.empty(), player.inventory.getItem(0))
        assertEquals(20.0, player.health)
        assertEquals(0, player.totalExperience)

        val stack2 = ItemStack.of(Material.HOPPER, 23)
        player.inventory.setItem(0, stack2)
        player.health = 2.5
        player.totalExperience = 5

        server.getWorld("world3")?.let { player.teleport(it.spawnLocation) }
        assertEquals(stack, player.inventory.getItem(0))
        assertEquals(5.5, player.health)
        assertEquals(10, player.totalExperience)

        server.getWorld("ungrouped")?.let { player.teleport(it.spawnLocation) }
        assertEquals(stack2, player.inventory.getItem(0))
        assertEquals(2.5, player.health)
        assertEquals(5, player.totalExperience)
    }

    @Test
    fun `World change with defaultUngroupedWorlds enabled`() {
        inventoriesConfig.defaultUngroupedWorlds = true
        inventoriesConfig.save()

        val player = server.addPlayer("Benji_0224")

        server.getWorld("default")?.let { player.teleport(it.spawnLocation) }
        val stack = ItemStack.of(Material.WATER_BUCKET, 64)
        player.inventory.setItem(0, stack)
        player.health = 5.5
        player.totalExperience = 10

        server.getWorld("ungrouped")?.let { player.teleport(it.spawnLocation) }
        assertEquals(stack, player.inventory.getItem(0))
        assertEquals(5.5, player.health)
        assertEquals(10, player.totalExperience)

        server.getWorld("default")?.let { player.teleport(it.spawnLocation) }
        assertEquals(stack, player.inventory.getItem(0))
        assertEquals(5.5, player.health)
        assertEquals(10, player.totalExperience)
    }

    @Test
    fun `World change with last_location optional share`() {
        inventoriesConfig.activeOptionalShares = Sharables.fromSharables(Sharables.LAST_LOCATION)

        val world1Loc = Location(Bukkit.getWorld("world1")!!, 1.0, 2.0, 3.0)
        val world2Loc = Location(Bukkit.getWorld("world2")!!, 4.0, 5.0, 6.0)

        val player = server.addPlayer("Benji_0224")
        assertTrue(player.teleport(world1Loc.clone()))
        assertLocationEquals(world1Loc, player.location)

        player.teleport(Bukkit.getWorld("world2")!!.spawnLocation.clone())
        assertLocationEquals(Bukkit.getWorld("world2")!!.spawnLocation, player.location)
        player.teleport(world2Loc.clone())
        assertLocationEquals(world2Loc, player.location)

        player.teleport(Bukkit.getWorld("world1")!!.spawnLocation.clone())
        assertLocationEquals(world1Loc, player.location)

        player.teleport(Bukkit.getWorld("world2")!!.spawnLocation.clone())
        assertLocationEquals(world2Loc, player.location)
    }
}
