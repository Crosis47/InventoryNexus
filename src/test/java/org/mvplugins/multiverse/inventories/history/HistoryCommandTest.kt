package org.mvplugins.multiverse.inventories.history

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.commands.AbstractCommandTest
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.concurrent.CompletableFuture
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HistoryCommandTest : AbstractCommandTest() {
    private val permission = "inventorynexus.history"
    private val otherLookups = mutableMapOf<Long, CompletableFuture<Optional<HistoryStore.Snapshot>>>()
    private lateinit var lookup: CompletableFuture<Optional<HistoryStore.Snapshot>>

    @BeforeTest
    fun installDeferredLookup() {
        lookup = CompletableFuture()
        val history = serviceLocator.getService(InventoryHistory::class.java)
        val store = Proxy.newProxyInstance(HistoryStore::class.java.classLoader, arrayOf(HistoryStore::class.java)) { _, method, args ->
            check(method.name == "find")
            if (args[0] == 42L) lookup else otherLookups.getValue(args[0] as Long)
        }
        InventoryHistory::class.java.getDeclaredField("store").apply { isAccessible = true }.set(history, store)
        InventoryHistory::class.java.getDeclaredField("settings").apply { isAccessible = true }
            .set(history, HistorySettings(true, Duration.ZERO, Duration.ofDays(2), Duration.ofHours(1), emptySet()))
    }

    @Test
    fun `allowed deferred results are delivered to player and console`() {
        player.addAttachment(multiverseInventories, permission, true)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 2))
        val before = snapshot(42, "captured-group")
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        val after = snapshot(43, "captured-group")
        otherLookups[43] = CompletableFuture.completedFuture(Optional.of(after))
        assertTrue(server.dispatchCommand(player, compareCommand("#43")))
        assertTrue(server.dispatchCommand(console, "inventorynexus history show 42"))
        assertNull(player.nextMessage())
        assertNull(console.nextMessage())

        lookup.complete(Optional.of(before))
        server.scheduler.performOneTick()

        assertTrue(console.nextMessage()?.startsWith("#42") == true)
        assertEquals("Profile owners captured-group", console.nextMessage())
        assertTrue(console.nextMessage()?.contains("diamond") == true)
        assertTrue(player.nextMessage()?.startsWith("From #42") == true)
        assertTrue(player.nextMessage()?.startsWith("To #43") == true)
        assertEquals("Profile owners captured-group", player.nextMessage())
        assertTrue(player.nextMessage()?.contains("diamond  2 -> 5") == true)
    }

    @Test
    fun `comparison still requires matching captured owners`() {
        player.addAttachment(multiverseInventories, permission, true)
        otherLookups[43] = CompletableFuture.completedFuture(Optional.of(snapshot(43, "other-group")))
        assertTrue(server.dispatchCommand(player, compareCommand("#43")))
        lookup.complete(Optional.of(snapshot(42, "captured-group")))

        server.scheduler.performOneTick()
        assertTrue(player.nextMessage()?.contains("same player and profile owners") == true)
        assertNull(player.nextMessage())
    }

    @Test
    fun `revoking permission after completion suppresses deferred errors`() {
        val access = player.addAttachment(multiverseInventories, permission, true)
        assertTrue(server.dispatchCommand(player, compareCommand()))
        lookup.completeExceptionally(IllegalStateException("database detail"))
        access.setPermission(permission, false)

        server.scheduler.performOneTick()
        assertNull(player.nextMessage())
    }

    @Test
    fun `a replacement session cannot receive an earlier session result`() {
        player.addAttachment(multiverseInventories, permission, true)
        assertTrue(server.dispatchCommand(player, compareCommand()))
        assertTrue(player.disconnect())
        val replacement = PlayerMock(server, player.name, player.uniqueId)
        server.addPlayer(replacement)
        replacement.addAttachment(multiverseInventories, permission, true)
        assertSame(replacement, server.getPlayer(player.uniqueId))
        assertTrue(player.isOnline())

        lookup.complete(Optional.empty())
        server.scheduler.performOneTick()
        assertNull(player.nextMessage())
        assertNull(replacement.nextMessage())
    }

    private fun snapshot(id: Long, owners: String): HistoryStore.Snapshot {
        val inventory = HistoryInventory.capture(player, setOf(HistoryInventory.Section.INVENTORY))
        val entry = HistoryStore.Entry(id, player.uniqueId, player.name, player.world.name, "SURVIVAL",
            owners, Instant.EPOCH, HistoryTrigger.MANUAL, inventory.occupiedSlots())
        return HistoryStore.Snapshot(entry, HistoryInventory.FORMAT_VERSION, 5019, "", inventory.encode())
    }

    private fun compareCommand(to: String = "current") = "inventorynexus history compare ${player.uniqueId} #42 $to"
}
