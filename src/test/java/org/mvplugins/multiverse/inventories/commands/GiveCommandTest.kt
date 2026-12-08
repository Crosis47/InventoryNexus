package org.mvplugins.multiverse.inventories.commands

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GiveCommandTest : AbstractCommandTest() {
    private val provider get() = serviceLocator.getService(InventoryDataProvider::class.java)
    private val source get() = serviceLocator.getService(ProfileDataSource::class.java)

    @Test
    fun `live command reports actual full partial and zero counts and enforces the cap`() {
        val prefix = "inventorynexus give ${player.name} ${player.world.name} diamond"
        fun run(amount: Int, expected: String) {
            assertTrue(server.dispatchCommand(console, "$prefix $amount"))
            val messages = generateSequence { console.nextMessage() }.toList()
            assertTrue(messages.any { it.contains(expected) }, "$expected in $messages")
        }
        run(5, "5")
        assertEquals(5, player.inventory.getItem(0)?.amount)
        for (slot in 1..35) player.inventory.setItem(slot, ItemStack.of(Material.STONE, 64))
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 62))
        run(5, "2 of 5")
        assertEquals(64, player.inventory.getItem(0)?.amount)
        run(5, "0 of 5")
        run(6401, "6400")
        assertEquals(64, player.inventory.getItem(0)?.amount)
    }

    @Test
    fun `missing stored main inventory is created with capped stacks and a scoped login reload`() {
        val target = server.getOfflinePlayer(UUID.randomUUID())
        val world = server.addSimpleWorld("archive").name
        val key = ProfileKey.of(ContainerType.WORLD, world, ProfileTypes.SURVIVAL, target)
        assertTrue(source.findPlayerProfile(key).join().isEmpty)
        val result = await(provider.give(target, world, ProfileTypes.SURVIVAL, ItemStack.of(Material.ENDER_PEARL, 600)) { true })
        assertEquals(576, result.accepted())
        assertEquals(InventoryDataProvider.EditResult.SAVED_FOR_LOGIN, result.result())
        val slots = source.findPlayerProfile(key).join().orElseThrow().get(Sharables.INVENTORY)
        assertEquals(36, slots.count { it.type == Material.ENDER_PEARL && it.amount == 16 })
        assertEquals(0, await(provider.give(target, world, ProfileTypes.SURVIVAL, ItemStack.of(Material.ENDER_PEARL)) { true }).accepted())
        val pending = source.getExistingGlobalProfile(GlobalProfileKey.of(target)).join().get()
        assertEquals(36, pending.inventoryReloadSlots().values.single().size)
    }

    @Test
    fun `shared world and mode routes give directly to the live group inventory`() {
        assertTrue(player.disconnect())
        serviceLocator.getService(PlayerInventoryCheckpoints::class.java).drainQuitSaves().join()
        val start = player.world.name
        val remote = server.addSimpleWorld("remote").name
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        val group = groups.newEmptyGroup("give-shared")
        group.addWorld(start)
        group.addWorld(remote)
        group.shares.add(Sharables.INVENTORY)
        groups.updateGroup(group)
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.setGamemodeShares(listOf("inventory_contents")).get()
        config.setEnableGamemodeShareHandling(true).get()
        assertTrue(player.reconnect())
        val cmd = "inventorynexus give ${player.name} $remote creative diamond 7"
        assertTrue(server.dispatchCommand(console, cmd))
        val messages = generateSequence { console.nextMessage() }.toList()
        assertTrue(messages.any { it.contains("Gave player") && it.contains("7") }, messages.toString())
        assertEquals(7, player.inventory.storageContents.filterNotNull().filter { it.type == Material.DIAMOND }.sumOf { it.amount })
        val remoteKey = ProfileKey.of(ContainerType.WORLD, remote, ProfileTypes.CREATIVE, player)
        assertTrue(source.findPlayerProfile(remoteKey).join().isEmpty)
    }

    @Test
    fun `owner change during stored lookup refuses the give and leaves both owners untouched`() {
        val checkpoints = serviceLocator.getService(PlayerInventoryCheckpoints::class.java)
        val remote = server.addSimpleWorld("remote").name
        val key = ProfileKey.of(ContainerType.WORLD, remote, ProfileTypes.SURVIVAL, player)
        assertFailsWith<CompletionException> {
            await(provider.give(player, remote, ProfileTypes.SURVIVAL, ItemStack.of(Material.DIAMOND)) {
                checkpoints.profileApplied(player, remote, GameMode.SURVIVAL)
                true
            })
        }
        assertTrue(player.inventory.isEmpty)
        assertTrue(source.findPlayerProfile(key).join().isEmpty)
    }

    @Test
    fun `journal failure leaves an absent inventory and no reload marker`() {
        val target = server.getOfflinePlayer(UUID.randomUUID())
        val world = server.addSimpleWorld("archive").name
        val journal = multiverseInventories.dataFolder.toPath().resolve("json-journal")
        val saved = journal.resolveSibling("json-journal-test-backup")
        Files.move(journal, saved)
        try {
            assertFailsWith<CompletionException> {
                await(provider.give(target, world, ProfileTypes.SURVIVAL, ItemStack.of(Material.DIAMOND)) { true })
            }
            assertTrue(source.findPlayerProfile(ProfileKey.of(ContainerType.WORLD, world, ProfileTypes.SURVIVAL, target)).join().isEmpty)
            assertTrue(source.getExistingGlobalProfile(GlobalProfileKey.of(target)).join().isEmpty)
        } finally {
            Files.move(saved, journal)
        }
    }

    private fun <T> await(future: CompletableFuture<T>): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!future.isDone && System.nanoTime() < deadline) {
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
        return future.orTimeout(1, TimeUnit.SECONDS).join()
    }
}
