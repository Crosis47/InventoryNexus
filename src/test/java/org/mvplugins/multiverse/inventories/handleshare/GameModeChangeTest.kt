package org.mvplugins.multiverse.inventories.handleshare

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.GameMode
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.event.GameModeChangeShareHandlingEvent
import org.mvplugins.multiverse.inventories.history.HistoryTrigger
import org.mvplugins.multiverse.inventories.history.RecordingHistory
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.util.PlayerStats
import org.mvplugins.multiverse.inventories.view.InventoryCommands
import kotlin.arrayOfNulls
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GameModeChangeTest : TestWithMockBukkit() {

    private lateinit var inventoriesConfig: InventoriesConfig
    private var survivalItems = arrayOfNulls<ItemStack>(PlayerStats.INVENTORY_SIZE)
    private var creativeItems = arrayOfNulls<ItemStack>(PlayerStats.INVENTORY_SIZE)

    @Test
    fun `mode veto leaves the carried inventory owned by the previous mode`() {
        val player = server.addPlayer("ModeVeto")
        val checkpoints = serviceLocator.getService(PlayerInventoryCheckpoints::class.java)
        val creative = ItemStack.of(Material.HOPPER, 2)
        player.gameMode = GameMode.CREATIVE
        player.inventory.setItem(0, creative)
        player.gameMode = GameMode.SURVIVAL

        val history = RecordingHistory(serviceLocator)
        val viewer = server.addPlayer("Restorer")
        viewer.addAttachment(multiverseInventories, "inventorynexus.history", true)
        viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        var veto = true
        server.pluginManager.registerEvents(object : Listener {
            @EventHandler
            fun onShare(event: GameModeChangeShareHandlingEvent) {
                event.isCancelled = veto
            }
        }, multiverseInventories)
        val diamond = ItemStack.of(Material.DIAMOND, 4)
        player.inventory.setItem(0, diamond)
        player.gameMode = GameMode.CREATIVE
        assertEquals(GameMode.CREATIVE, player.gameMode)
        assertEquals(GameMode.SURVIVAL, checkpoints.savedOwner(player).orElseThrow().mode())
        assertEquals(diamond, player.inventory.getItem(0))
        val carried = history.capture(player)
        assertEquals("SURVIVAL", carried.entry().mode())
        assertEquals(diamond, history.item(carried))
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(carried, player))
        assertEquals("SURVIVAL", history.history.compareWithCurrent(carried, player).mode())

        player.inventory.setItem(0, diamond.asQuantity(5))
        server.pluginManager.callEvent(PlayerDeathEvent(player, DamageSource.builder(DamageType.GENERIC).build(),
            mutableListOf(), 0, null, false))
        val death = history.latest(player, HistoryTrigger.DEATH)
        assertEquals("SURVIVAL", death.entry().mode())
        assertEquals(carried.entry().owners(), death.entry().owners())
        assertEquals(diamond.asQuantity(5), history.item(death))

        player.gameMode = GameMode.SPECTATOR
        assertTrue(history.history.capture(player, HistoryTrigger.MANUAL).join().isEmpty)
        assertFailsWith<IllegalArgumentException> { history.history.compareToCurrent(carried, player) }

        veto = false
        player.inventory.setItem(0, diamond.asQuantity(6))
        player.gameMode = GameMode.CREATIVE
        val departed = history.latest(player, HistoryTrigger.GAME_MODE_CHANGE)
        assertEquals("SURVIVAL", departed.entry().mode())
        assertEquals(carried.entry().owners(), departed.entry().owners())
        assertEquals(diamond.asQuantity(6), history.item(departed))
        assertEquals(GameMode.CREATIVE, checkpoints.savedOwner(player).orElseThrow().mode())
        assertEquals(creative, player.inventory.getItem(0))
        val arrived = history.capture(player, HistoryTrigger.ADMIN_EDIT)
        assertEquals("CREATIVE", arrived.entry().mode())
        assertEquals(creative, history.item(arrived))
        assertFailsWith<IllegalArgumentException> { history.history.compareToCurrent(carried, player) }
        history.assertDestinationRestoreRefused(viewer, carried)
        player.gameMode = GameMode.SURVIVAL
        assertEquals(diamond.asQuantity(6), player.inventory.getItem(0))
    }

    @Test
    fun `history skips a fully bypassed mode until a profile is loaded`() {
        inventoriesConfig.setEnableBypassPermissions(true).get()
        val player = server.addPlayer("ModeBypass")
        val history = RecordingHistory(serviceLocator)
        val item = ItemStack.of(Material.DIAMOND)
        player.inventory.setItem(0, item)
        val source = history.capture(player)
        val bypass = player.addAttachment(multiverseInventories, "inventorynexus.bypass.gamemode.creative", true)

        player.gameMode = GameMode.CREATIVE
        assertEquals(GameMode.CREATIVE, player.gameMode)
        assertEquals(item, player.inventory.getItem(0))
        bypass.remove()
        assertTrue(history.history.capture(player, HistoryTrigger.MANUAL).join().isEmpty)
        player.addAttachment(multiverseInventories, "inventorynexus.history", true)
        assertTrue(server.dispatchCommand(player, "inventorynexus history capture ModeBypass"))
        server.scheduler.performOneTick()
        assertTrue(generateSequence(player::nextMessage).any {
            it == "No new inventory snapshot for ModeBypass. Possible reasons include unchanged data, " +
                "Spectator mode, or unverified inventory ownership."
        })
        assertFailsWith<IllegalArgumentException> { history.history.compareToCurrent(source, player) }

        player.gameMode = GameMode.ADVENTURE
        val recovered = history.capture(player, HistoryTrigger.SHUTDOWN)
        assertEquals("ADVENTURE", recovered.entry().mode())
        assertEquals(listOf("No inventory differences."), history.history.compareToCurrent(recovered, player))
    }

    @BeforeTest
    fun setUp() {
        inventoriesConfig = serviceLocator.getActiveService(InventoriesConfig::class.java).takeIf { it != null } ?: run {
            throw IllegalStateException("InventoriesConfig is not available as a service")
        }

        writeResourceToConfigFile("/gameplay/gamemode_change_groups.yml", "groups.yml")
        multiverseInventories.reloadConfig()
        inventoriesConfig.enableGamemodeShareHandling = true

        survivalItems[0] = ItemStack.of(Material.STONE_BRICKS, 64)
        survivalItems[1] = ItemStack.of(Material.SAND, 64)

        creativeItems[0] = ItemStack.of(Material.HOPPER, 64)
        creativeItems[1] = ItemStack.of(Material.CAMPFIRE, 64)

        server.addSimpleWorld("world")
        server.addSimpleWorld("ungrouped")
    }

    @Test
    fun `Test change game mode for grouped worlds with total_xp disabled share`() {
        val player = server.addPlayer("Benji_0224")
        assertTrue(player.teleport(Bukkit.getWorld("world")!!.spawnLocation))

        player.inventory.contents = survivalItems.clone()
        player.totalExperience = 123

        player.gameMode = org.bukkit.GameMode.CREATIVE
        Thread.sleep(5)
        assertInventoryEquals(arrayOfNulls(PlayerStats.INVENTORY_SIZE), player.inventory.contents)
        assertEquals(123, player.totalExperience)

        player.inventory.contents = creativeItems.clone()
        player.totalExperience = 321

        player.gameMode = org.bukkit.GameMode.SURVIVAL
        Thread.sleep(5)
        assertInventoryEquals(survivalItems, player.inventory.contents)
        assertEquals(321, player.totalExperience)

        player.gameMode = org.bukkit.GameMode.CREATIVE
        Thread.sleep(5)
        assertInventoryEquals(creativeItems, player.inventory.contents)
        assertEquals(321, player.totalExperience)
    }

    @Test
    fun `Test change game mode for ungrouped worlds`() {
        val player = server.addPlayer("Benji_0224")
        assertTrue(player.teleport(Bukkit.getWorld("ungrouped")!!.spawnLocation))

        player.inventory.contents = survivalItems.clone()
        player.totalExperience = 123

        player.gameMode = org.bukkit.GameMode.CREATIVE
        Thread.sleep(5)
        assertInventoryEquals(arrayOfNulls(PlayerStats.INVENTORY_SIZE), player.inventory.contents)
        assertEquals(0, player.totalExperience)

        player.inventory.contents = creativeItems.clone()
        player.totalExperience = 321

        player.gameMode = org.bukkit.GameMode.SURVIVAL
        Thread.sleep(5)
        assertInventoryEquals(survivalItems, player.inventory.contents)
        assertEquals(123, player.totalExperience)

        player.gameMode = org.bukkit.GameMode.CREATIVE
        Thread.sleep(5)
        assertInventoryEquals(creativeItems, player.inventory.contents)
        assertEquals(321, player.totalExperience)
    }

    @Test
    fun `Test change game mode for ungrouped worlds with last_location`() {
        inventoriesConfig.defaultUngroupedWorlds = false
        inventoriesConfig.useOptionalsForUngroupedWorlds = true
        inventoriesConfig.activeOptionalShares = Sharables.fromSharables(Sharables.LAST_LOCATION)

        val survivalLocation = Location(Bukkit.getWorld("ungrouped")!!, 1.0, 2.0, 3.0)
        val creativeLocation = Location(Bukkit.getWorld("ungrouped")!!, 4.0, 5.0, 6.0)

        val player = server.addPlayer("Benji_0224")
        assertTrue(player.teleport(survivalLocation.clone()))
        player.inventory.contents = survivalItems.clone()

        player.gameMode = org.bukkit.GameMode.CREATIVE
        assertInventoryEquals(arrayOfNulls(PlayerStats.INVENTORY_SIZE), player.inventory.contents)
        assertLocationEquals(survivalLocation, player.location)

        assertTrue(player.teleport(creativeLocation.clone()))
        player.inventory.contents = creativeItems.clone()

        player.gameMode = org.bukkit.GameMode.SURVIVAL
        assertInventoryEquals(survivalItems, player.inventory.contents)
        assertLocationEquals(survivalLocation, player.location)

        player.gameMode = org.bukkit.GameMode.CREATIVE
        assertInventoryEquals(creativeItems, player.inventory.contents)
        assertLocationEquals(creativeLocation, player.location)
    }

    @Test
    fun `Test change game mode for ungrouped worlds with useOptionalsForUngroupedWorlds disabled`() {
        inventoriesConfig.defaultUngroupedWorlds = false
        inventoriesConfig.useOptionalsForUngroupedWorlds = false
        inventoriesConfig.activeOptionalShares = Sharables.fromSharables(Sharables.LAST_LOCATION)

        val survivalLocation = Location(Bukkit.getWorld("ungrouped")!!, 1.0, 2.0, 3.0)
        val creativeLocation = Location(Bukkit.getWorld("ungrouped")!!, 4.0, 5.0, 6.0)

        val player = server.addPlayer("Benji_0224")
        assertTrue(player.teleport(survivalLocation.clone()))
        player.inventory.contents = survivalItems.clone()

        player.gameMode = org.bukkit.GameMode.CREATIVE
        Thread.sleep(5)
        assertInventoryEquals(arrayOfNulls(PlayerStats.INVENTORY_SIZE), player.inventory.contents)
        assertLocationEquals(survivalLocation, player.location)

        assertTrue(player.teleport(creativeLocation.clone()))
        player.inventory.contents = creativeItems.clone()

        player.gameMode = org.bukkit.GameMode.SURVIVAL
        Thread.sleep(5)
        assertInventoryEquals(survivalItems, player.inventory.contents)
        assertLocationEquals(creativeLocation, player.location)

        player.gameMode = org.bukkit.GameMode.CREATIVE
        Thread.sleep(5)
        assertInventoryEquals(creativeItems, player.inventory.contents)
        assertLocationEquals(creativeLocation, player.location)
    }
}
