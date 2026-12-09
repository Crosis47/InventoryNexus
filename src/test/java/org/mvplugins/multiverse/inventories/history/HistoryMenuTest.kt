package org.mvplugins.multiverse.inventories.history

import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import java.time.Instant
import java.util.Optional
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HistoryMenuTest : TestWithMockBukkit() {

    @Test
    fun `deferred previews require current permission origin and latest request`() {
        val viewer = server.addPlayer()
        val permission = "inventorynexus.history"
        val access = viewer.addAttachment(multiverseInventories, permission, true)
        val menu = serviceLocator.getService(HistoryMenu::class.java)

        fun request(message: String): CompletableFuture<Optional<HistoryStore.Snapshot>> =
            CompletableFuture<Optional<HistoryStore.Snapshot>>().also { menu.preview(viewer, it, message) }

        val denied = request("denied")
        denied.complete(Optional.empty())
        access.setPermission(permission, false)
        server.scheduler.performOneTick()
        assertNull(viewer.nextMessage())

        access.setPermission(permission, true)
        val oldOrigin = request("old origin")
        viewer.openInventory(Bukkit.createInventory(null, 9))
        oldOrigin.complete(Optional.empty())
        server.scheduler.performOneTick()
        assertNull(viewer.nextMessage())

        val superseded = request("superseded")
        val latest = request("latest")
        superseded.complete(Optional.empty())
        latest.complete(Optional.empty())
        server.scheduler.performOneTick()
        assertEquals("latest", viewer.nextMessage())
        assertNull(viewer.nextMessage())
    }

    @Test
    fun `snapshot inventory and ender chest block item transfers and allow navigation`() {
        val source = server.addPlayer()
        val viewer = server.addPlayer()
        viewer.isOp = true
        source.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 7))
        source.inventory.helmet = ItemStack.of(Material.IRON_HELMET)
        source.inventory.setItemInOffHand(ItemStack.of(Material.SHIELD))
        source.enderChest.setItem(2, ItemStack.of(Material.EMERALD, 3))
        val inventory = HistoryInventory.capture(source, HistoryInventory.Section.entries.toSet())
        val entry = HistoryStore.Entry(42, source.uniqueId, source.name, source.world.name, "SURVIVAL",
            "{}", Instant.EPOCH, HistoryTrigger.MANUAL, 4)
        var returned = false

        serviceLocator.getService(HistoryMenu::class.java).showInventory(viewer, entry, inventory) { returned = true }
        val preview = viewer.openInventory.topInventory
        assertEquals(7, assertNotNull(preview.getItem(27)).amount)
        assertEquals(Material.IRON_HELMET, preview.getItem(36)?.type)
        assertEquals(Material.SHIELD, preview.getItem(40)?.type)

        val attempts = listOf(
            ClickType.LEFT to InventoryAction.PICKUP_ALL,
            ClickType.SHIFT_LEFT to InventoryAction.MOVE_TO_OTHER_INVENTORY,
            ClickType.NUMBER_KEY to InventoryAction.HOTBAR_SWAP,
            ClickType.DOUBLE_CLICK to InventoryAction.COLLECT_TO_CURSOR,
            ClickType.SWAP_OFFHAND to InventoryAction.HOTBAR_SWAP,
            ClickType.DROP to InventoryAction.DROP_ONE_SLOT
        )
        for ((click, action) in attempts) {
            val slot = if (click == ClickType.SHIFT_LEFT) preview.size else 27
            val event = InventoryClickEvent(viewer.openInventory, InventoryType.SlotType.CONTAINER, slot, click, action)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled, click.name)
        }
        val creative = InventoryCreativeEvent(viewer.openInventory, InventoryType.SlotType.CONTAINER, 27,
            ItemStack.of(Material.DIAMOND))
        server.pluginManager.callEvent(creative)
        assertTrue(creative.isCancelled)
        val drag = InventoryDragEvent(viewer.openInventory, ItemStack.empty(), ItemStack.of(Material.DIAMOND), false,
            mapOf(27 to ItemStack.of(Material.DIAMOND)))
        server.pluginManager.callEvent(drag)
        assertTrue(drag.isCancelled)

        fun click(slot: Int) {
            val event = InventoryClickEvent(viewer.openInventory, InventoryType.SlotType.CONTAINER, slot,
                ClickType.LEFT, InventoryAction.PICKUP_ALL)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled)
        }
        val permission = viewer.addAttachment(multiverseInventories, "inventorynexus.history", false)
        click(53)
        server.scheduler.performOneTick()
        assertSame(preview, viewer.openInventory.topInventory)
        viewer.removeAttachment(permission)
        click(53)
        assertSame(preview, viewer.openInventory.topInventory)
        server.scheduler.performOneTick()
        val enderChest = viewer.openInventory.topInventory
        assertEquals(3, enderChest.getItem(2)?.amount)
        click(2)
        click(27)
        server.scheduler.performOneTick()
        assertEquals(7, viewer.openInventory.topInventory.getItem(27)?.amount)
        click(45)
        server.scheduler.performOneTick()
        assertTrue(returned)
        assertEquals(7, source.inventory.getItem(0)?.amount)
        assertEquals(3, source.enderChest.getItem(2)?.amount)
    }
}
