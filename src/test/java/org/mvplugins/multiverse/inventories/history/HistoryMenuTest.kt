package org.mvplugins.multiverse.inventories.history

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.view.InventoryCommands
import org.mvplugins.multiverse.inventories.view.ModifiableInventoryHolder
import org.mvplugins.multiverse.inventories.view.ReadOnlyInventoryHolder
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HistoryMenuTest : TestWithMockBukkit() {

    @Test
    fun `admin history follows the recorded group and mode through to a snapshot`() {
        serviceLocator.getService(InventoriesConfig::class.java).enableGamemodeShareHandling = true
        val viewer = server.addPlayer("Historian")
        viewer.addAttachment(multiverseInventories, InventoryAdminMenu.HISTORY_PERMISSION, true)
        val player = HistoryStore.PlayerEntry(UUID.randomUUID(), "ArchivedPlayer")
        val owners = """{"inventory":[["GROUP","archive","CREATIVE"]]}"""
        val entry = HistoryStore.Entry(42, player.id(), player.name(), "archived_world", "CREATIVE",
            owners, Instant.EPOCH, HistoryTrigger.MANUAL, 1)
        viewer.inventory.setItem(0, ItemStack.of(Material.EMERALD, 3))
        val snapshot = HistoryInventory.capture(viewer, setOf(HistoryInventory.Section.INVENTORY))
        val store = Proxy.newProxyInstance(HistoryStore::class.java.classLoader, arrayOf(HistoryStore::class.java)) { _, method, args ->
            when (method.name) {
                "listPlayers" -> CompletableFuture.completedFuture(listOf(player))
                "listLayouts" -> {
                    assertEquals(player.id(), args[0])
                    CompletableFuture.completedFuture(listOf(HistoryStore.Layout("layout", owners)))
                }
                "listInLayouts" -> {
                    assertEquals(player.id(), args[0])
                    assertEquals(setOf("layout"), args[1])
                    CompletableFuture.completedFuture(listOf(entry))
                }
                "find" -> {
                    assertEquals(42L, args[0])
                    CompletableFuture.completedFuture(Optional.of(
                        HistoryStore.Snapshot(entry, HistoryInventory.FORMAT_VERSION, 5019, "", snapshot.encode())))
                }
                else -> error("Unexpected history store call: ${method.name}")
            }
        }
        val history = serviceLocator.getService(InventoryHistory::class.java)
        InventoryHistory::class.java.getDeclaredField("store").apply { isAccessible = true }.set(history, store)
        InventoryHistory::class.java.getDeclaredField("settings").apply { isAccessible = true }
            .set(history, HistorySettings(true, Duration.ZERO, Duration.ofDays(2), Duration.ofHours(1), emptySet()))

        assertTrue(server.dispatchCommand(viewer, "inventorynexus admin"))
        assertEquals("InventoryNexus Admin", title(viewer))
        click(viewer, 15)
        assertEquals("InventoryNexus Admin", title(viewer))
        click(viewer, 11)
        await { title(viewer) == "Inventory history · Players" }
        clickChoice(viewer, player.name())
        await { title(viewer) == "ArchivedPlayer · Worlds and groups" }
        clickChoice(viewer, "archive")
        assertEquals("archive · Game-mode profiles", title(viewer))
        clickChoice(viewer, "Creative profile")
        await { title(viewer) == "Snapshots · archive · creative" }
        clickChoice(viewer, "Snapshot #42")
        await { title(viewer) == "Snapshot #42 · ArchivedPlayer" }
        assertEquals(3, viewer.openInventory.topInventory.getItem(27)?.amount)
        click(viewer, 45)
        await { title(viewer) == "Snapshots · archive · creative" }
        click(viewer, 29)
        click(viewer, 29)
        click(viewer, 29)
        await { title(viewer) == "Inventory history · Players" }
        click(viewer, 29)
        assertEquals("InventoryNexus Admin", title(viewer))
    }

    @Test
    fun `admin current mode edits the selected stored group and keeps other scopes unchanged`() {
        serviceLocator.getService(InventoriesConfig::class.java).enableGamemodeShareHandling = true
        val source = serviceLocator.getService(ProfileDataSource::class.java)
        val viewer = server.addPlayer("Editor")
        val access = viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        val id = UUID.randomUUID()
        val group = ProfileKey.of(ContainerType.GROUP, "archive", ProfileTypes.CREATIVE, id, "StoredPlayer")
        val survival = group.forProfileType(ProfileTypes.SURVIVAL)
        val world = ProfileKey.of(ContainerType.WORLD, "archive", ProfileTypes.CREATIVE, id, "StoredPlayer")
        fun store(key: ProfileKey, material: Material, count: Int) {
            val profile = PlayerProfile.newProfile(key)
            profile.set(Sharables.INVENTORY, arrayOfNulls<ItemStack>(36).also { it[0] = ItemStack.of(material, count) })
            source.updatePlayerProfile(profile).join()
        }
        store(group, Material.DIAMOND, 5)
        store(survival, Material.COAL, 2)
        store(world, Material.EMERALD, 3)

        assertTrue(server.dispatchCommand(viewer, "inventorynexus admin"))
        assertEquals("InventoryNexus Admin", title(viewer))
        click(viewer, 11)
        assertEquals("InventoryNexus Admin", title(viewer))
        click(viewer, 15)
        assertEquals("Current inventory · Players", title(viewer))
        clickChoice(viewer, "StoredPlayer")
        await { title(viewer) == "StoredPlayer · Worlds and groups" }
        assertEquals(Material.BOOKSHELF, viewer.openInventory.topInventory.getItem(0)?.type)
        click(viewer, 0)
        assertEquals("archive · Game-mode profiles", title(viewer))
        clickChoice(viewer, "Creative profile")
        await { title(viewer) == "StoredPlayer @ archive · creative" }
        assertTrue(viewer.openInventory.topInventory.holder is ReadOnlyInventoryHolder)
        assertEquals(5, viewer.openInventory.topInventory.getItem(0)?.amount)
        click(viewer, 45)
        access.setPermission(InventoryCommands.MODIFY_PERMISSION, true)
        clickChoice(viewer, "Creative profile")
        await { viewer.openInventory.topInventory.holder is ModifiableInventoryHolder }
        click(viewer, 0)
        click(viewer, 1)
        click(viewer, 45)
        assertEquals("archive · Game-mode profiles", title(viewer))
        assertEquals(5, source.findPlayerProfile(group).join().get().get(Sharables.INVENTORY)[1]?.amount)
        assertEquals(2, source.findPlayerProfile(survival).join().get().get(Sharables.INVENTORY)[0]?.amount)
        assertEquals(3, source.findPlayerProfile(world).join().get().get(Sharables.INVENTORY)[0]?.amount)
    }

    @Test
    fun `admin current opens live inventory directly when mode profiles are disabled`() {
        val viewer = server.addPlayer("Viewer")
        assertTrue(server.dispatchCommand(viewer, "inventorynexus admin"))
        assertTrue(viewer.openInventory.topInventory?.holder !is ReadOnlyInventoryHolder)
        viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val target = server.addPlayer("Target")
        target.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))

        assertTrue(server.dispatchCommand(viewer, "inventorynexus admin"))
        click(viewer, 15)
        clickChoice(viewer, "Target")
        await { title(viewer) == "Target · Worlds and groups" }
        click(viewer, 0)
        await { viewer.openInventory.topInventory.holder is ModifiableInventoryHolder }
        assertEquals(4, viewer.openInventory.topInventory.getItem(0)?.amount)
        click(viewer, 0)
        click(viewer, 1)
        click(viewer, 45)
        assertEquals(4, target.inventory.getItem(1)?.amount)
    }

    @Test
    fun `deferred previews require current permission origin and latest request`() {
        val viewer = server.addPlayer()
        val permission = "inventorynexus.history"
        val access = viewer.addAttachment(multiverseInventories, permission, true)
        val menu = serviceLocator.getService(InventoryAdminMenu::class.java)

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

        serviceLocator.getService(InventoryAdminMenu::class.java).showInventory(viewer, entry, inventory) { returned = true }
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

    private fun title(viewer: Player) = PlainTextComponentSerializer.plainText().serialize(viewer.openInventory.title())

    private fun clickChoice(viewer: Player, label: String) {
        val menu = viewer.openInventory.topInventory
        val slot = (0 until menu.size).first { index ->
            menu.getItem(index)?.itemMeta?.customName()?.let(PlainTextComponentSerializer.plainText()::serialize) == label
        }
        click(viewer, slot)
    }

    private fun click(viewer: Player, slot: Int) {
        val event = InventoryClickEvent(viewer.openInventory, InventoryType.SlotType.CONTAINER, slot,
            ClickType.LEFT, InventoryAction.PICKUP_ALL)
        server.pluginManager.callEvent(event)
        assertTrue(event.isCancelled)
        server.scheduler.performOneTick()
    }

    private fun await(ready: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!ready() && System.nanoTime() < deadline) {
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
        assertTrue(ready(), "Expected the next inventory to open")
    }
}
