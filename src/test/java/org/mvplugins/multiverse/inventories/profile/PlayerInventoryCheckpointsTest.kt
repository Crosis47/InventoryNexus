package org.mvplugins.multiverse.inventories.profile

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.PlayerInventory
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.event.ReadOnlyShareHandlingEvent
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerInventoryCheckpointsTest : TestWithMockBukkit() {

    @Test
    fun `a vetoed join load keeps both the native inventory and pending request`() {
        val player = RecordingPlayer(server, "PendingJoin")
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        data.modifyGlobalProfile(GlobalProfileKey.of(player)) { it.setLoadOnLogin(true) }.join()
        server.pluginManager.registerEvents(object : Listener {
            @EventHandler
            fun onLoad(event: ReadOnlyShareHandlingEvent) {
                event.isCancelled = true
            }
        }, multiverseInventories)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 6))
        server.addPlayer(player)
        assertEquals(6, player.inventory.getItem(0)?.amount)
        assertTrue(data.getGlobalProfile(GlobalProfileKey.of(player)).join().shouldLoadOnLogin())
        assertTrue(serviceLocator.getService(PlayerInventoryCheckpoints::class.java).savedOwner(player).isEmpty)
    }

    @Test
    fun `quit still saves inventory if the optional position cannot be obtained`() {
        val player = RecordingPlayer(server, "QuitCustody")
        server.addPlayer(player)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 6))
        player.failLocation = true
        server.pluginManager.callEvent(PlayerQuitEvent(player, null as String?))
        player.failLocation = false
        serviceLocator.getService(PlayerInventoryCheckpoints::class.java).drainQuitSaves().join()
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val key = ProfileKey.of(ContainerType.WORLD, player.world.name, ProfileTypes.SURVIVAL, player)
        assertEquals(6, data.findPlayerProfile(key).join().orElseThrow()
            .get(org.mvplugins.multiverse.inventories.share.Sharables.INVENTORY)[0].amount)
    }

    @Test
    fun `shutdown drains good saves after a synchronous capture failure`() {
        val bad = RecordingPlayer(server, "FirstShutdown")
        val good = RecordingPlayer(server, "SecondShutdown")
        val other = RecordingPlayer(server, "ThirdShutdown")
        listOf(bad, good, other).forEach(server::addPlayer)
        val first = server.onlinePlayers.first() as RecordingPlayer
        val remaining = listOf(bad, good, other).filter { it != first }
        remaining.forEach { it.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 2)) }
        val paths = remaining.map {
            multiverseInventories.dataFolder.resolve("worlds/${it.world.name}/${it.name}.json")
        }
        first.failInventory = true
        try {
            server.pluginManager.disablePlugin(multiverseInventories)
        } finally {
            first.failInventory = false
        }
        paths.forEach { assertTrue(it.isFile, "Shutdown did not persist ${it.name}") }
    }

    @Test
    fun `periodic checkpoints save changes and wait for items held on the cursor`() {
        val file = multiverseInventories.dataFolder.resolve("config.yml")
        YamlConfiguration.loadConfiguration(file).apply {
            set("performance.inventory-checkpoint-interval-seconds", 1)
            save(file)
        }
        multiverseInventories.reloadConfig()
        val player = RecordingPlayer(server, "CheckpointTest")
        server.addPlayer(player)
        server.scheduler.performOneTick()
        assertEquals(listOf(0), player.savedCounts)

        server.scheduler.performTicks(20)
        assertEquals(listOf(0), player.savedCounts)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))
        player.setItemOnCursor(ItemStack.of(Material.EMERALD))
        server.scheduler.performTicks(20)
        assertEquals(listOf(0), player.savedCounts)

        player.setItemOnCursor(ItemStack.of(Material.AIR))
        server.scheduler.performTicks(20)
        assertEquals(listOf(0, 4), player.savedCounts)
    }

    @Test
    fun `login keeps the saved native inventory when the last profile world is stale`() {
        val player = RecordingPlayer(server, "RecoveryTest")
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        data.modifyGlobalProfile(GlobalProfileKey.of(player)) { profile ->
            profile.setLastWorld("stale-world").get()
        }.join()
        player.persistentDataContainer.set(NamespacedKey(multiverseInventories, "inventory-world"),
            PersistentDataType.STRING, player.world.name)
        player.persistentDataContainer.set(NamespacedKey(multiverseInventories, "inventory-game-mode"),
            PersistentDataType.STRING, GameMode.SURVIVAL.name)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))

        server.addPlayer(player)

        assertEquals(4, player.inventory.getItem(0)?.amount)
        val stale = ProfileKey.of(ContainerType.WORLD, "stale-world", ProfileTypes.SURVIVAL, player)
        assertTrue(data.findPlayerProfile(stale).join().isEmpty)
    }

    private class RecordingPlayer(server: ServerMock, name: String) : PlayerMock(server, name) {
        val savedCounts = mutableListOf<Int>()
        var failInventory = false
        var failLocation = false

        override fun getInventory(): PlayerInventory {
            check(!failInventory) { "Synchronous test inventory capture failure" }
            return super.getInventory()
        }

        override fun getLocation(): Location {
            check(!failLocation) { "Test location unavailable" }
            return super.getLocation()
        }

        override fun saveData() {
            savedCounts.add(inventory.getItem(0)?.amount ?: 0)
        }
    }
}
