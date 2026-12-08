package org.mvplugins.multiverse.inventories.view

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InventoryEditorTest : TestWithMockBukkit() {
    private val provider get() = serviceLocator.getService(InventoryDataProvider::class.java)
    private val source get() = serviceLocator.getService(ProfileDataSource::class.java)
    private val gui get() = serviceLocator.getService(InventoryGUIHelper::class.java)
    private val checkpoints get() = serviceLocator.getService(PlayerInventoryCheckpoints::class.java)

    @Test
    fun `stored reads select Creative and group owners without materializing Survival`() {
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        val group = groups.newEmptyGroup("vault")
        group.addWorld("archive")
        group.shares.add(Sharables.INVENTORY)
        groups.updateGroup(group)
        serviceLocator.getService(InventoriesConfig::class.java).enableGamemodeShareHandling = true
        val id = UUID.randomUUID()
        val target = server.getOfflinePlayer(id)
        val key = ProfileKey.of(ContainerType.GROUP, group.name, ProfileTypes.CREATIVE, id, "OfflineEditor")
        val profile = PlayerProfile.newProfile(key)
        profile.set(Sharables.INVENTORY, items(0, Material.DIAMOND, 5))
        source.updatePlayerProfile(profile).join()

        val loaded = await(provider.loadKnownWorld(target, "ARCHIVE"))
        assertEquals("archive", loaded.world())
        assertEquals(InventoryStatus.STORED_INVENTORY, loaded.data().status)
        assertEquals(ProfileTypes.CREATIVE, loaded.type())
        assertEquals(key, loaded.owners()[Sharables.INVENTORY])
        assertEquals(ContainerType.WORLD, loaded.owners()[Sharables.ARMOR]!!.containerType)
        assertEquals(5, loaded.data().contents[0].amount)
        assertTrue(source.findPlayerProfile(key.forProfileType(ProfileTypes.SURVIVAL)).join().isEmpty)
        assertTrue(source.findPlayerProfile(ProfileKey.of(ContainerType.WORLD, "archive", ProfileTypes.CREATIVE, target)).join().isEmpty)
    }

    @Test
    fun `missing inventory has an absent result while corrupt storage fails the read`() {
        val world = server.addSimpleWorld("bad_archive")
        val target = server.getOfflinePlayer(UUID.randomUUID())
        assertEquals(InventoryStatus.NO_DATA_FOUND, await(provider.load(target, world.name)).data().status)
        val key = ProfileKey.of(ContainerType.WORLD, world.name, ProfileTypes.SURVIVAL, target)
        val profile = PlayerProfile.newProfile(key)
        profile.set(Sharables.INVENTORY, items(0, Material.DIAMOND, 5))
        source.updatePlayerProfile(profile).join()
        val file = multiverseInventories.dataFolder.resolve("worlds/${world.name}/${target.name ?: target.uniqueId}.json")
        assertTrue(file.isFile)
        file.writeText("invalid json")
        serviceLocator.getService(org.mvplugins.multiverse.inventories.profile.ProfileCacheManager::class.java).clearAllCache()
        assertFailsWith<CompletionException> { await(provider.load(target, world.name)) }
    }

    @Test
    fun `a closed draft conserves items and competing or permission revoked drafts cannot commit`() {
        val editor = server.addPlayer("Editor")
        editor.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val competitor = server.addPlayer("Competitor")
        competitor.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val target = server.addPlayer("Target")
        val world = target.world.name
        target.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        val snapshot = provider.load(target, world).join()
        val original = InventorySlots.of(snapshot.data())
        val unchanged = ModifiableInventoryHolder(target, editor, snapshot)
        assertEquals(InventoryDataProvider.EditResult.UNCHANGED, unchanged.close(editor, provider).join())
        assertTrue(source.findPlayerProfile(snapshot.owners()[Sharables.INVENTORY]).join().isEmpty)

        val first = ModifiableInventoryHolder(target, editor, snapshot)
        val second = ModifiableInventoryHolder(target, competitor, snapshot)
        val firstGui = Bukkit.createInventory(first, 45)
        val secondGui = Bukkit.createInventory(second, 45)
        gui.populateInventoryGUI(firstGui, snapshot.data(), true)
        gui.populateInventoryGUI(secondGui, snapshot.data(), true)
        first.click(editor, firstGui, 0, gui)
        first.click(editor, firstGui, 36, gui)
        assertEquals(5, firstGui.getItem(0)!!.amount)
        first.click(editor, firstGui, 0, gui)
        first.click(editor, firstGui, 1, gui)
        second.click(competitor, secondGui, 0, gui)
        second.click(competitor, secondGui, 2, gui)
        target.inventory.setItem(7, ItemStack.of(Material.GOLD_INGOT, 2))
        assertEquals(5, target.inventory.getItem(0)!!.amount)
        assertTrue(editor.inventory.isEmpty)
        // MockBukkit's native player save is unimplemented. The live edit still applies.
        assertEquals(InventoryDataProvider.EditResult.LIVE_SAVE_DEFERRED, first.close(editor, provider).join())
        assertFailsWith<CompletionException> { second.close(competitor, provider).join() }
        assertEquals(InventoryDataProvider.EditResult.UNCHANGED, second.close(competitor, provider).join())
        assertEquals(5, target.inventory.getItem(1)!!.amount)
        assertEquals(2, target.inventory.getItem(7)!!.amount)
        assertNull(target.inventory.getItem(2))
        assertTrue(editor.inventory.isEmpty)
        assertTrue(competitor.inventory.isEmpty)

        val next = provider.load(target, world).join()
        val revoked = ModifiableInventoryHolder(target, editor, next)
        revoked.click(editor, firstGui, 1, gui)
        revoked.click(editor, firstGui, 2, gui)
        editor.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, false)
        assertFailsWith<CompletionException> { revoked.close(editor, provider).join() }
        assertEquals(5, target.inventory.getItem(1)!!.amount)
        assertNull(target.inventory.getItem(2))
        assertEquals(5, original.contents()[0]!!.amount)
    }

    @Test
    fun `a mode change or target disconnect refuses a live snapshot and leaves custody on the target`() {
        serviceLocator.getService(InventoriesConfig::class.java).enableGamemodeShareHandling = true
        val editor = server.addPlayer("Editor")
        editor.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val target = server.addPlayer("Target")
        val world = target.world.name
        target.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        val snapshot = provider.load(target, world).join()
        val original = InventorySlots.of(snapshot.data())
        val moved = InventorySlots(items(1, Material.DIAMOND, 5), original.armor(), original.offHand())

        checkpoints.profileApplied(target, world, GameMode.CREATIVE)
        assertFailsWith<CompletionException> { provider.commit(editor, snapshot, original, moved).join() }
        checkpoints.profileApplied(target, world, GameMode.SURVIVAL)
        assertTrue(target.disconnect())
        assertFailsWith<CompletionException> { provider.commit(editor, snapshot, original, moved).join() }
        checkpoints.drainQuitSaves().get(5, TimeUnit.SECONDS)
        assertEquals(5, source.findPlayerProfile(snapshot.owners()[Sharables.INVENTORY]).join()
            .orElseThrow().get(Sharables.INVENTORY)[0].amount)
        assertTrue(editor.inventory.isEmpty)
    }

    @Test
    fun `read only and editor click routing keep real cursors and padding out of custody`() {
        val editor = server.addPlayer("Editor")
        editor.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val target = server.addPlayer("Target")
        target.inventory.setItem(0, ItemStack.of(Material.IRON_HELMET))
        val snap = provider.load(target, target.world.name).join()
        val read = Bukkit.createInventory(ReadOnlyInventoryHolder(), 45)
        gui.populateInventoryGUI(read, snap.data(), false)
        val readView = assertNotNull(editor.openInventory(read))
        val readClick = InventoryClickEvent(readView, InventoryType.SlotType.CONTAINER, 0, ClickType.LEFT, InventoryAction.PICKUP_ALL)
        server.pluginManager.callEvent(readClick)
        assertTrue(readClick.isCancelled)

        val edit = Bukkit.createInventory(ModifiableInventoryHolder(target, editor, snap), 45)
        gui.populateInventoryGUI(edit, snap.data(), true)
        val editView = assertNotNull(editor.openInventory(edit))
        fun click(slot: Int, type: ClickType = ClickType.LEFT) {
            val event = InventoryClickEvent(editView, InventoryType.SlotType.CONTAINER, slot, type, InventoryAction.PICKUP_ALL)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled)
        }
        click(0, ClickType.SHIFT_LEFT)
        click(0)
        click(41)
        click(36)
        assertTrue(editor.itemOnCursor.isEmpty)
        assertTrue(editor.inventory.isEmpty)
        assertEquals(Material.IRON_HELMET, edit.getItem(36)!!.type)
        assertTrue(edit.getItem(41) != null)
        editor.closeInventory()
        assertEquals(Material.IRON_HELMET, target.inventory.helmet!!.type)
    }

    @Test
    fun `deferred commands check the viewer session and current command permissions`() {
        val viewer = server.addPlayer("Viewer")
        val target = server.addPlayer("Target")
        val world = target.world.name
        viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        assertTrue(server.dispatchCommand(viewer, "inventorynexus view Target $world"))
        server.scheduler.performTicks(2)
        assertTrue(viewer.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)
        viewer.closeInventory()
        assertTrue(server.dispatchCommand(viewer, "inventorynexus view Target $world"))
        viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, false)
        server.scheduler.performTicks(2)
        assertFalse(viewer.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)

        viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        assertTrue(server.dispatchCommand(viewer, "inventorynexus modify Target $world"))
        viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, false)
        server.scheduler.performTicks(2)
        assertFalse(viewer.openInventory?.topInventory?.holder is ModifiableInventoryHolder)

        viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        assertTrue(server.dispatchCommand(viewer, "inventorynexus view Target $world"))
        assertTrue(viewer.disconnect())
        server.scheduler.performTicks(2)
        assertFalse(viewer.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)
    }

    private fun items(slot: Int, material: Material, count: Int) =
        arrayOfNulls<ItemStack>(36).also { it[slot] = ItemStack.of(material, count) }

    private fun <T> await(future: CompletableFuture<T>): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!future.isDone && System.nanoTime() < deadline) {
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
        return future.orTimeout(1, TimeUnit.SECONDS).join()
    }
}
