package org.mvplugins.multiverse.inventories.profile

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerInventoryCheckpointsTest : TestWithMockBukkit() {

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

        override fun saveData() {
            savedCounts.add(inventory.getItem(0)?.amount ?: 0)
        }
    }
}
