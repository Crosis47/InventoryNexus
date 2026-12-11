package org.mvplugins.multiverse.inventories.view

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.bukkit.entity.Player
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.history.HistoryStore
import org.mvplugins.multiverse.inventories.history.InventoryAdminMenu
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager
import org.mvplugins.multiverse.inventories.internal.inject.PluginServiceLocator
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import java.util.Optional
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
import kotlin.test.assertSame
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
    fun `direct inventory view selects a playable profile while the target is in Spectator`() {
        serviceLocator.getService(InventoriesConfig::class.java).setEnableGamemodeShareHandling(true).get()
        val target = server.addPlayer("Target")
        target.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))
        target.gameMode = GameMode.SPECTATOR
        target.inventory.setItem(0, ItemStack.of(Material.COAL, 9))
        val loaded = await(provider.loadKnownWorld(target, target.world.name))
        assertEquals(ProfileTypes.SURVIVAL, loaded.type())
        assertEquals(Material.DIAMOND, loaded.data().contents[0]?.type)
        assertEquals(4, loaded.data().contents[0]?.amount)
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
        target.inventory.setItem(0, ItemStack.of(Material.SHIELD))
        val snap = provider.load(target, target.world.name).join()
        val read = Bukkit.createInventory(ReadOnlyInventoryHolder(), 45)
        gui.populateInventoryGUI(read, snap.data(), false)
        val readView = assertNotNull(editor.openInventory(read))
        assertEquals("Hotbar Slot 2", label(read.getItem(1)))
        assertEquals("Inventory Slot 1", label(read.getItem(9)))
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
        click(40)
        assertEquals("Hotbar Slot 1", label(edit.getItem(0)))
        assertTrue(editor.itemOnCursor.isEmpty)
        assertTrue(editor.inventory.isEmpty)
        assertEquals(Material.SHIELD, edit.getItem(40)!!.type)
        assertTrue(edit.getItem(41) != null)
        editor.closeInventory()
        assertEquals(Material.SHIELD, target.inventory.itemInOffHand.type)
    }

    @Test
    fun `slot helper accepts empty and filler items in padding but rejects ordinary items there`() {
        val air = ItemStack(Material.AIR)
        val filler = gui.createFillerItemForSlot(41, true)
        val ordinary = ItemStack.of(Material.DIAMOND)
        assertTrue(gui.isFillerItem(filler))
        for (slot in 41..44) {
            assertTrue(gui.isValidItemForSlot(air, slot))
            assertTrue(gui.isValidItemForSlot(filler, slot))
            assertFalse(gui.isValidItemForSlot(ordinary, slot))
        }
        for (slot in 36..39) {
            assertFalse(gui.isValidItemForSlot(ordinary, slot))
        }
        assertTrue(gui.isValidItemForSlot(ordinary, 40))
        assertTrue(gui.isValidItemForSlot(ordinary, 0))
    }

    @Test
    fun `quantity edits and catalog placements remain in the draft until close`() {
        val editor = server.addPlayer("Editor")
        editor.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val target = server.addPlayer("Target")
        target.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 12))
        target.inventory.setItem(2, ItemStack.of(Material.COAL, 4))
        assertTrue(server.dispatchCommand(editor, "inventorynexus modify Target ${target.world.name}"))
        server.scheduler.performTicks(2)
        val view = editor.openInventory
        val top = assertNotNull(view.topInventory)
        assertTrue(top.holder is ModifiableInventoryHolder)

        fun click(slot: Int, type: ClickType = ClickType.LEFT) {
            val event = InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, slot, type, InventoryAction.PICKUP_ALL)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled)
        }
        fun diamond(type: ClickType) {
            click(52)
            click('D' - 'A')
            while ((0 until 45).none { top.getItem(it)?.type == Material.DIAMOND }) {
                assertEquals(Material.ARROW, top.getItem(51)?.type)
                click(51)
            }
            click((0 until 45).first { top.getItem(it)?.type == Material.DIAMOND }, type)
        }

        click(0, ClickType.RIGHT)
        click(49, ClickType.RIGHT)
        click(47)
        assertEquals(27, top.getItem(0)?.amount)
        click(2, ClickType.RIGHT)
        click(51)
        assertEquals("Hotbar Slot 3", label(top.getItem(2)))
        diamond(ClickType.RIGHT)
        click(36)
        assertEquals(Material.GRAY_STAINED_GLASS_PANE, top.getItem(36)?.type)
        click(0)
        assertEquals(28, top.getItem(0)?.amount)
        diamond(ClickType.LEFT)
        click(9)
        assertEquals(64, top.getItem(9)?.amount)
        click(9, ClickType.RIGHT)
        click(49)
        assertEquals(64, top.getItem(9)?.amount)
        assertEquals(12, target.inventory.getItem(0)?.amount)
        assertEquals(4, target.inventory.getItem(2)?.amount)
        assertNull(target.inventory.getItem(9))
        assertTrue(editor.inventory.isEmpty)
        assertTrue(editor.itemOnCursor.isEmpty)

        click(52)
        assertEquals("Exit", label(top.getItem(46)))
        click(46)
        server.scheduler.performOneTick()
        assertEquals(28, target.inventory.getItem(0)?.amount)
        assertNull(target.inventory.getItem(2))
        assertEquals(64, target.inventory.getItem(9)?.amount)
    }

    @Test
    fun `grouped worlds are listed by group and Creative uses the edited inventory`() {
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.setEnableGamemodeShareHandling(true).get()
        config.setAlwaysWriteWorldProfile(true).get()
        val world = server.addSimpleWorld("editor_world")
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        val group = groups.newEmptyGroup("editor_group")
        group.addWorld(world.name)
        group.shares.add(Sharables.INVENTORY)
        groups.updateGroup(group)

        val player = server.addPlayer("Editor")
        player.isOp = true
        player.teleport(world.spawnLocation)
        player.inventory.setItem(0, ItemStack.of(Material.STONE, 3))
        player.gameMode = GameMode.CREATIVE
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))
        player.gameMode = GameMode.SURVIVAL
        val mirror = ProfileKey.of(ContainerType.WORLD, world.name, ProfileTypes.CREATIVE, player)
        val owner = ProfileKey.of(ContainerType.GROUP, group.name, ProfileTypes.CREATIVE, player)
        assertEquals(4, source.findPlayerProfile(mirror).join().orElseThrow().get(Sharables.INVENTORY)[0]?.amount)
        assertEquals(4, source.getPlayerProfile(owner).join().get(Sharables.INVENTORY)[0]?.amount)
        assertEquals(3, player.inventory.getItem(0)?.amount)

        fun click(slot: Int, type: ClickType = ClickType.LEFT) {
            val event = InventoryClickEvent(player.openInventory, InventoryType.SlotType.CONTAINER, slot, type,
                InventoryAction.PICKUP_ALL)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled)
            server.scheduler.performOneTick()
        }
        fun choose(name: String, material: Material): org.bukkit.inventory.Inventory {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val top = player.openInventory.topInventory
                val slot = (0 until top.size).firstOrNull {
                    top.getItem(it)?.type == material && label(top.getItem(it)) == name
                }
                if (slot != null) {
                    click(slot)
                    return top
                }
                server.scheduler.performOneTick()
                Thread.sleep(2)
            }
            error("Missing menu item: $name")
        }

        assertTrue(server.dispatchCommand(player, "inventorynexus admin"))
        click(15)
        choose("Editor", Material.PLAYER_HEAD)
        val scopes = choose(group.name, Material.BOOKSHELF)
        assertTrue(scopes.contents.none { it?.type == Material.GRASS_BLOCK && label(it) == world.name })
        choose("Creative profile", Material.NAME_TAG)
        choose("Creative Catalog", Material.GRASS_BLOCK)
        click(45)
        assertTrue(player.openInventory.topInventory.holder is ModifiableInventoryHolder)
        click(0, ClickType.RIGHT)
        click(49)
        click(45)
        await(checkpoints.pendingInventoryEdit(player.uniqueId) ?: CompletableFuture.completedFuture(null))
        assertEquals(3, player.inventory.getItem(0)?.amount)

        player.gameMode = GameMode.CREATIVE
        assertEquals(GameMode.CREATIVE, player.gameMode)
        assertEquals(5, player.inventory.getItem(0)?.amount)
        assertEquals(5, source.findPlayerProfile(owner).join().orElseThrow().get(Sharables.INVENTORY)[0]?.amount)
        assertEquals(4, source.findPlayerProfile(mirror).join().orElseThrow().get(Sharables.INVENTORY)[0]?.amount)
    }

    @Test
    fun `Ender Chest has read only and editable tabs and replays offline edits on login`() {
        val editor = server.addPlayer("Editor")
        val target = server.addPlayer("Target")
        val access = editor.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        val world = target.world.name
        target.enderChest.setItem(26, ItemStack.of(Material.EMERALD, 4))

        fun open(command: String) {
            assertTrue(server.dispatchCommand(editor, "inventorynexus $command Target $world"))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                server.scheduler.performOneTick()
                Thread.sleep(2)
                if (editor.openInventory.topInventory?.getItem(53)?.type == Material.ENDER_CHEST) return
            } while (System.nanoTime() < deadline)
            error("The inventory did not open with an Ender Chest tab")
        }
        fun click(slot: Int, type: ClickType = ClickType.LEFT) {
            val event = InventoryClickEvent(editor.openInventory, InventoryType.SlotType.CONTAINER, slot, type,
                InventoryAction.PICKUP_ALL)
            server.pluginManager.callEvent(event)
            assertTrue(event.isCancelled)
            server.scheduler.performOneTick()
        }

        open("view")
        click(53)
        assertEquals(4, editor.openInventory.topInventory.getItem(26)?.amount)
        assertEquals("Ender Chest Slot 1", label(editor.openInventory.topInventory.getItem(0)))
        click(26)
        click(0)
        editor.closeInventory()
        assertEquals(4, target.enderChest.getItem(26)?.amount)
        assertNull(target.enderChest.getItem(0))

        access.setPermission(InventoryCommands.MODIFY_PERMISSION, true)
        open("modify")
        click(53)
        click(26, ClickType.RIGHT)
        click(49)
        click(53)
        assertEquals(4, target.enderChest.getItem(26)?.amount)
        editor.closeInventory()
        assertEquals(5, target.enderChest.getItem(26)?.amount)

        assertTrue(target.disconnect())
        await(checkpoints.drainQuitSaves())
        open("modify")
        click(53)
        click(26)
        click(0)
        editor.closeInventory()
        await(checkpoints.pendingInventoryEdit(target.uniqueId) ?: CompletableFuture.completedFuture(null))
        val returning = org.mockbukkit.mockbukkit.entity.PlayerMock(server, target.name, target.uniqueId)
        returning.enderChest.setItem(26, ItemStack.of(Material.EMERALD, 5))
        server.addPlayer(returning)
        assertTrue(returning.isOnline)
        assertEquals(5, returning.enderChest.getItem(0)?.amount)
        assertNull(returning.enderChest.getItem(26))
    }

    @Test
    fun `out of order commands cannot replace or save the latest editor draft`() {
        val viewer = server.addPlayer("Viewer")
        viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val target = server.addPlayer("Target")
        target.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        val snapshot = provider.load(target, target.world.name).join()
        val old = serviceLocator.deferredInventoryCommand(viewer, target)
        val latest = serviceLocator.deferredInventoryCommand(viewer, target, modify = true)
        latest.complete(snapshot)
        server.scheduler.performOneTick()
        val draft = viewer.openInventory
        assertTrue(draft.topInventory.holder is ModifiableInventoryHolder)
        for (slot in listOf(0, 1)) {
            server.pluginManager.callEvent(InventoryClickEvent(draft, InventoryType.SlotType.CONTAINER,
                slot, ClickType.LEFT, InventoryAction.PICKUP_ALL))
        }
        assertEquals(5, draft.topInventory.getItem(1)?.amount)

        old.complete(snapshot)
        server.scheduler.performOneTick()
        assertSame(draft, viewer.openInventory)
        assertEquals(5, target.inventory.getItem(0)?.amount)
        assertNull(target.inventory.getItem(1))

        val issuer = serviceLocator.getService(MVCommandManager::class.java).getCommandIssuer(viewer)
        serviceLocator.getService(InventoryAdminMenu::class.java).open(viewer, issuer)
        assertEquals(5, target.inventory.getItem(1)?.amount)
        assertTrue(target.inventory.getItem(0).let { it == null || it.isEmpty })
    }

    @Test
    fun `a newer admin request supersedes a command from the same view`() {
        val viewer = server.addPlayer("Viewer")
        viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        viewer.addAttachment(multiverseInventories, InventoryAdminMenu.HISTORY_PERMISSION, true)
        val target = server.addPlayer("Target")
        val snapshot = provider.load(target, target.world.name).join()
        val menu = serviceLocator.getService(InventoryAdminMenu::class.java)
        val issuer = serviceLocator.getService(MVCommandManager::class.java).getCommandIssuer(viewer)
        menu.open(viewer, issuer)
        val origin = viewer.openInventory
        val command = serviceLocator.deferredInventoryCommand(viewer, target)
        val admin = CompletableFuture<Optional<HistoryStore.Snapshot>>().also {
            menu.preview(viewer, it, "No snapshot found")
        }

        command.complete(snapshot)
        server.scheduler.performOneTick()
        assertSame(origin, viewer.openInventory)
        admin.complete(Optional.empty())
        server.scheduler.performOneTick()
        assertTrue(generateSequence(viewer::nextMessage).any { it == "No snapshot found" })

        val pending = serviceLocator.deferredInventoryCommand(viewer, target)
        menu.open(viewer, issuer)
        val newerMenu = viewer.openInventory
        pending.complete(snapshot)
        server.scheduler.performOneTick()
        assertSame(newerMenu, viewer.openInventory)
    }

    @Test
    fun `deferred commands check the origin viewer session and current command permissions`() {
        val viewer = server.addPlayer("Viewer")
        val target = server.addPlayer("Target")
        val world = target.world.name
        val viewAccess = viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        assertTrue(server.dispatchCommand(viewer, "inventorynexus view Target $world"))
        server.scheduler.performTicks(2)
        assertTrue(viewer.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)
        viewer.closeInventory()
        val snapshot = provider.load(target, world).join()
        val changedView = serviceLocator.deferredInventoryCommand(viewer, target)
        val unrelated = Bukkit.createInventory(null, 9)
        viewer.openInventory(unrelated)
        changedView.complete(snapshot)
        server.scheduler.performOneTick()
        assertSame(unrelated, viewer.openInventory.topInventory)

        val deniedView = serviceLocator.deferredInventoryCommand(viewer, target)
        deniedView.complete(snapshot)
        viewAccess.setPermission(InventoryCommands.VIEW_PERMISSION, false)
        server.scheduler.performTicks(2)
        assertFalse(viewer.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)

        val modifyAccess = viewer.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val deniedModify = serviceLocator.deferredInventoryCommand(viewer, target, modify = true)
        deniedModify.complete(snapshot)
        modifyAccess.setPermission(InventoryCommands.MODIFY_PERMISSION, false)
        server.scheduler.performTicks(2)
        assertFalse(viewer.openInventory?.topInventory?.holder is ModifiableInventoryHolder)

        viewAccess.setPermission(InventoryCommands.VIEW_PERMISSION, true)
        val disconnected = serviceLocator.deferredInventoryCommand(viewer, target)
        assertTrue(viewer.disconnect())
        val replacement = PlayerMock(server, viewer.name, viewer.uniqueId)
        server.addPlayer(replacement)
        replacement.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        val replacementRequest = serviceLocator.deferredInventoryCommand(replacement, target)
        assertSame(replacement, server.getPlayer(viewer.uniqueId))
        assertTrue(viewer.isOnline)
        disconnected.complete(snapshot)
        server.scheduler.performTicks(2)
        assertFalse(viewer.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)
        assertFalse(replacement.openInventory?.topInventory?.holder is ReadOnlyInventoryHolder)
        replacementRequest.complete(snapshot)
        server.scheduler.performOneTick()
        assertTrue(replacement.openInventory.topInventory.holder is ReadOnlyInventoryHolder)
    }

    private fun items(slot: Int, material: Material, count: Int) =
        arrayOfNulls<ItemStack>(36).also { it[slot] = ItemStack.of(material, count) }

    private fun label(item: ItemStack?) =
        item?.itemMeta?.customName()?.let(PlainTextComponentSerializer.plainText()::serialize)

    private fun <T> await(future: CompletableFuture<T>): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!future.isDone && System.nanoTime() < deadline) {
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
        return future.orTimeout(1, TimeUnit.SECONDS).join()
    }
}

internal fun PluginServiceLocator.deferredInventoryCommand(
    viewer: Player,
    target: Player,
    modify: Boolean = false,
): CompletableFuture<InventorySnapshot> =
    CompletableFuture<InventorySnapshot>().also { pending ->
        val issuer = getService(MVCommandManager::class.java).getCommandIssuer(viewer)
        getService(InventoryCommands::class.java).open(issuer, viewer, target, modify) { pending }
    }
