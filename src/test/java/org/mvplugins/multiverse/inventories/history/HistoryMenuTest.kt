package org.mvplugins.multiverse.inventories.history

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.view.InventoryCommands
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider
import org.mvplugins.multiverse.inventories.view.ModifiableInventoryHolder
import org.mvplugins.multiverse.inventories.view.ReadOnlyInventoryHolder
import org.mvplugins.multiverse.inventories.view.deferredInventoryCommand
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.OptionalLong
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

class HistoryMenuTest : TestWithMockBukkit() {

    @Test
    fun `admin history follows the recorded group and mode through to a snapshot`() {
        serviceLocator.getService(InventoriesConfig::class.java).enableGamemodeShareHandling = true
        val viewer = server.addPlayer("Historian")
        viewer.addAttachment(multiverseInventories, InventoryAdminMenu.HISTORY_PERMISSION, true)
        val player = HistoryStore.PlayerEntry(UUID.randomUUID(), "ArchivedPlayer")
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        val group = groups.newEmptyGroup("archive")
        group.addWorld(server.addSimpleWorld("archived_world").name)
        groups.updateGroup(group)
        val owners = """{"inventory":[["GROUP","archive","CREATIVE"]],"ender_chest":[["WORLD","archived_world","CREATIVE"]]}"""
        val entry = HistoryStore.Entry(42, player.id(), player.name(), "archived_world", "CREATIVE",
            owners, Instant.EPOCH, HistoryTrigger.MANUAL, 1)
        viewer.inventory.setItem(0, ItemStack.of(Material.EMERALD, 3))
        val snapshot = HistoryInventory.capture(viewer, setOf(HistoryInventory.Section.INVENTORY))
        val store = Proxy.newProxyInstance(HistoryStore::class.java.classLoader, arrayOf(HistoryStore::class.java)) { _, method, args ->
            when (method.name) {
                "listPlayers" -> CompletableFuture.completedFuture(listOf(player))
                "listLayouts" -> {
                    assertEquals(player.id(), args[0])
                    CompletableFuture.completedFuture(listOf(HistoryStore.Layout("layout", owners),
                        HistoryStore.Layout("spectator", """{"inventory":[["GROUP","archive","SPECTATOR"]]}""")))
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
        assertEquals(Material.BARRIER, viewer.openInventory.topInventory.getItem(22)?.type)
        click(viewer, 15)
        assertEquals("InventoryNexus Admin", title(viewer))
        click(viewer, 11)
        await { title(viewer) == "Inventory history · Players" }
        assertEquals(Material.BARRIER, viewer.openInventory.topInventory.getItem(33)?.type)
        clickChoice(viewer, player.name())
        await { title(viewer) == "ArchivedPlayer · Worlds and groups" }
        assertEquals(Material.BARRIER, viewer.openInventory.topInventory.getItem(33)?.type)
        assertTrue(viewer.openInventory.topInventory.contents.none { it?.type == Material.GRASS_BLOCK })
        clickChoice(viewer, "archive")
        assertEquals("archive · Game-mode profiles", title(viewer))
        assertEquals(Material.BARRIER, viewer.openInventory.topInventory.getItem(33)?.type)
        assertEquals(1, viewer.openInventory.topInventory.contents.count { it?.type == Material.NAME_TAG })
        clickChoice(viewer, "Creative profile")
        await { title(viewer) == "Snapshots · archive · creative" }
        assertEquals(Material.BARRIER, viewer.openInventory.topInventory.getItem(33)?.type)
        clickChoice(viewer, "Snapshot #42")
        await { title(viewer) == "Snapshot #42 · ArchivedPlayer" }
        assertEquals(Material.BARRIER, viewer.openInventory.topInventory.getItem(46)?.type)
        assertEquals(3, viewer.openInventory.topInventory.getItem(27)?.amount)
        click(viewer, 45)
        await { title(viewer) == "Snapshots · archive · creative" }
        click(viewer, 29)
        click(viewer, 29)
        click(viewer, 29)
        await { title(viewer) == "Inventory history · Players" }
        click(viewer, 29)
        assertEquals("InventoryNexus Admin", title(viewer))
        clickChoice(viewer, "Exit")
        assertTrue(viewer.openInventory.topInventory?.holder !is ReadOnlyInventoryHolder)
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
        store(group.forProfileType(ProfileTypes.SPECTATOR), Material.IRON_BLOCK, 4)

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
        assertEquals(2, viewer.openInventory.topInventory.contents.count { it?.type == Material.NAME_TAG })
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
    fun `grouped worlds hide their profile rows but keep each world specific Ender Chest accessible`() {
        val source = serviceLocator.getService(ProfileDataSource::class.java)
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        val group = groups.newEmptyGroup("vault")
        val first = server.addSimpleWorld("member_one")
        val second = server.addSimpleWorld("member_two")
        val ungrouped = server.addSimpleWorld("solitary")
        group.addWorld(first.name)
        group.addWorld(second.name)
        group.shares.add(Sharables.INVENTORY)
        groups.updateGroup(group)
        val playerId = UUID.randomUUID()
        for ((world, count) in listOf(first to 4, second to 7, ungrouped to 9)) {
            val key = ProfileKey.of(ContainerType.WORLD, world.name, ProfileTypes.SURVIVAL, playerId, "SavedPlayer")
            val profile = PlayerProfile.newProfile(key)
            profile.set(Sharables.ENDER_CHEST, arrayOfNulls<ItemStack>(27).also { it[26] = ItemStack.of(Material.EMERALD, count) })
            source.updatePlayerProfile(profile).join()
        }
        val viewer = server.addPlayer("Viewer")
        viewer.addAttachment(multiverseInventories, InventoryCommands.VIEW_PERMISSION, true)
        assertTrue(server.dispatchCommand(viewer, "inventorynexus admin"))
        click(viewer, 15)
        clickChoice(viewer, "SavedPlayer")
        await { title(viewer) == "SavedPlayer · Worlds and groups" }
        val worlds = viewer.openInventory.topInventory.contents.filter { it?.type == Material.GRASS_BLOCK }
        val onlyWorld = assertNotNull(worlds.single()?.itemMeta?.customName())
        assertEquals("solitary", PlainTextComponentSerializer.plainText().serialize(onlyWorld))
        clickChoice(viewer, group.name)
        assertEquals("vault · Choose world", title(viewer))
        clickChoice(viewer, second.name)
        await { title(viewer) == "SavedPlayer @ member_two · vault" }
        click(viewer, 53)
        assertEquals(7, viewer.openInventory.topInventory.getItem(26)?.amount)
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
    fun `unchanged event captures wait for a real save and Spectator generates no capture`() {
        val player = server.addPlayer("Player")
        val history = serviceLocator.getService(InventoryHistory::class.java)
        val pending = CompletableFuture<OptionalLong>()
        val captures = mutableListOf<HistoryStore.Capture>()
        val store = Proxy.newProxyInstance(HistoryStore::class.java.classLoader, arrayOf(HistoryStore::class.java)) { _, method, args ->
            check(method.name == "record")
            captures.add(args[0] as HistoryStore.Capture)
            if (captures.size == 1) pending else CompletableFuture.completedFuture(OptionalLong.of(captures.size.toLong()))
        }
        InventoryHistory::class.java.getDeclaredField("store").apply { isAccessible = true }.set(history, store)
        InventoryHistory::class.java.getDeclaredField("settings").apply { isAccessible = true }
            .set(history, HistorySettings(true, Duration.ZERO, Duration.ofDays(2), Duration.ofHours(1),
                setOf(HistoryTrigger.MANUAL, HistoryTrigger.DEATH, HistoryTrigger.ADMIN_EDIT)))

        player.inventory.setItem(0, ItemStack.of(Material.EMERALD, 3))
        val first = history.capture(player, HistoryTrigger.MANUAL)
        val duplicate = history.capture(player, HistoryTrigger.DEATH)
        assertEquals(1, captures.size)
        assertFalse(duplicate.isDone)
        pending.completeExceptionally(IllegalStateException("test write failure"))
        assertFailsWith<CompletionException> { first.join() }
        assertFailsWith<CompletionException> { duplicate.join() }
        assertEquals(2L, history.capture(player, HistoryTrigger.MANUAL).join().orElseThrow())
        assertTrue(history.capture(player, HistoryTrigger.ADMIN_EDIT).join().isEmpty)

        player.gameMode = GameMode.SPECTATOR
        assertTrue(history.capture(player, HistoryTrigger.MANUAL).join().isEmpty)
        player.gameMode = GameMode.SURVIVAL
        player.inventory.setItem(0, ItemStack.of(Material.EMERALD, 4))
        assertEquals(3L, history.capture(player, HistoryTrigger.ADMIN_EDIT).join().orElseThrow())
    }

    @Test
    fun `restore confirms first and commits a recoverable backup before replacing carried inventory`() {
        val player = server.addPlayer("Target")
        val viewer = server.addPlayer("Restorer")
        val access = viewer.addAttachment(multiverseInventories, InventoryAdminMenu.HISTORY_PERMISSION, true)
        val history = serviceLocator.getService(InventoryHistory::class.java)
        val backups = mutableListOf<Pair<HistoryStore.Capture, CompletableFuture<OptionalLong>>>()
        lateinit var saved: HistoryStore.Capture
        val store = Proxy.newProxyInstance(HistoryStore::class.java.classLoader, arrayOf(HistoryStore::class.java)) { _, method, args ->
            check(method.name == "record")
            val capture = args[0] as HistoryStore.Capture
            if (capture.trigger() == HistoryTrigger.PRE_RESTORE) {
                CompletableFuture<OptionalLong>().also { backups.add(capture to it) }
            } else {
                saved = capture
                CompletableFuture.completedFuture(OptionalLong.of(41))
            }
        }
        InventoryHistory::class.java.getDeclaredField("store").apply { isAccessible = true }.set(history, store)
        InventoryHistory::class.java.getDeclaredField("settings").apply { isAccessible = true }
            .set(history, HistorySettings(true, Duration.ZERO, Duration.ofDays(2), Duration.ofHours(1), setOf(HistoryTrigger.MANUAL)))
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))
        player.inventory.helmet = ItemStack.of(Material.IRON_HELMET)
        player.inventory.setItemInOffHand(ItemStack.of(Material.SHIELD))
        player.enderChest.setItem(0, ItemStack.of(Material.GOLD_INGOT, 3))
        history.capture(player, HistoryTrigger.MANUAL).join()
        player.inventory.setItem(0, ItemStack.of(Material.EMERALD, 8))
        player.inventory.setItem(1, ItemStack.of(Material.COAL, 2))
        player.inventory.helmet = ItemStack.empty()
        player.inventory.setItemInOffHand(ItemStack.empty())
        player.enderChest.setItem(0, ItemStack.of(Material.GOLD_INGOT, 6))
        val menu = serviceLocator.getService(InventoryAdminMenu::class.java)
        val entry = HistoryStore.Entry(41, saved.player(), saved.name(), saved.world(), saved.mode(), saved.owners(),
            saved.capturedAt(), saved.trigger(), saved.occupiedSlots())
        val preview = HistoryInventory.decode(saved.formatVersion(), saved.payload())
        fun openPreview() = menu.showInventory(viewer, entry, preview) {}
        fun begin() {
            clickChoice(viewer, "Restore Inventory")
            assertEquals("Restore Snapshot #41", title(viewer))
        }
        fun confirm() = clickChoice(viewer, "Confirm Restore")

        openPreview()
        assertNull(viewer.openInventory.topInventory.getItem(51))
        access.setPermission(InventoryCommands.MODIFY_PERMISSION, true)
        openPreview()
        begin()
        assertEquals(0, backups.size)
        clickChoice(viewer, "Exit")
        assertEquals(0, backups.size)
        assertEquals(8, player.inventory.getItem(0)?.amount)

        openPreview()
        begin()
        confirm()
        assertEquals(1, backups.size)
        assertEquals(8, player.inventory.getItem(0)?.amount)
        backups[0].second.completeExceptionally(IllegalStateException("simulated backup failure"))
        server.scheduler.performOneTick()
        assertEquals(8, player.inventory.getItem(0)?.amount)
        assertEquals("Snapshot #41 · Target", title(viewer))

        begin()
        confirm()
        val (conflicted, waiting) = backups[1]
        assertEquals(HistoryTrigger.PRE_RESTORE, conflicted.trigger())
        player.inventory.setItem(2, ItemStack.of(Material.REDSTONE))
        waiting.complete(OptionalLong.of(42))
        server.scheduler.performOneTick()
        assertEquals(8, player.inventory.getItem(0)?.amount)
        assertEquals(Material.REDSTONE, player.inventory.getItem(2)?.type)

        begin()
        confirm()
        val (before, accepted) = backups[2]
        val recovery = HistoryInventory.decode(before.formatVersion(), before.payload())
        assertEquals(8, recovery.copyItem(HistoryInventory.Section.INVENTORY, 0)?.amount)
        assertEquals(Material.REDSTONE, recovery.copyItem(HistoryInventory.Section.INVENTORY, 2)?.type)
        assertEquals(6, recovery.copyItem(HistoryInventory.Section.ENDER_CHEST, 0)?.amount)
        accepted.complete(OptionalLong.of(43))
        server.scheduler.performOneTick()
        assertEquals(Material.DIAMOND, player.inventory.getItem(0)?.type)
        assertEquals(4, player.inventory.getItem(0)?.amount)
        assertNull(player.inventory.getItem(1))
        assertNull(player.inventory.getItem(2))
        assertEquals(Material.IRON_HELMET, player.inventory.helmet?.type)
        assertEquals(Material.SHIELD, player.inventory.itemInOffHand.type)
        assertEquals(6, player.enderChest.getItem(0)?.amount)
        assertEquals("Snapshot #41 · Target", title(viewer))
        assertTrue(generateSequence(viewer::nextMessage).any { it.contains("Pre-restore snapshot #43 was saved.") })

        access.setPermission(InventoryCommands.VIEW_PERMISSION, true)
        val laterTarget = server.addPlayer("LaterTarget")
        val laterInventory = serviceLocator.getService(InventoryDataProvider::class.java)
            .load(laterTarget, laterTarget.world.name).join()
        val laterPreview = HistoryStore.Snapshot(
            HistoryStore.Entry(99, laterTarget.uniqueId, laterTarget.name, laterTarget.world.name, saved.mode(),
                saved.owners(), saved.capturedAt(), saved.trigger(), saved.occupiedSlots()),
            saved.formatVersion(), saved.dataVersion(), "", saved.payload(),
        )
        fun deferCommand(modify: Boolean): () -> Unit {
            val pending = serviceLocator.deferredInventoryCommand(viewer, laterTarget, modify)
            return { pending.complete(laterInventory) }
        }
        fun deferPreview(): () -> Unit {
            val pending = CompletableFuture<Optional<HistoryStore.Snapshot>>()
            menu.preview(viewer, pending, "No snapshot found")
            return { pending.complete(Optional.of(laterPreview)) }
        }
        fun confirmWithDifferentItems() {
            player.inventory.setItem(0, ItemStack.of(Material.EMERALD, 8))
            openPreview()
            begin()
            confirm()
            assertEquals(Material.EMERALD, player.inventory.getItem(0)?.type)
        }
        fun completeRestore() {
            val backupId = 40L + backups.size
            assertTrue(backups.last().second.complete(OptionalLong.of(backupId)))
            server.scheduler.performOneTick()
            assertEquals(Material.DIAMOND, player.inventory.getItem(0)?.type)
            assertEquals(4, player.inventory.getItem(0)?.amount)
            assertTrue(generateSequence(viewer::nextMessage).any {
                it.startsWith("Restored snapshot #41 ") && it.endsWith("Pre-restore snapshot #$backupId was saved.")
            })
        }

        val laterTitle = "LaterTarget @ ${laterTarget.world.name}"
        val newerRequests = listOf(
            laterTitle to { deferCommand(false) },
            "Modify $laterTitle" to { deferCommand(true) },
            "Snapshot #99 · LaterTarget" to ::deferPreview,
        )
        for ((expectedTitle, startRequest) in newerRequests) {
            confirmWithDifferentItems()
            val confirmation = viewer.openInventory
            val finishNewer = startRequest()
            completeRestore()
            assertSame(confirmation, viewer.openInventory, expectedTitle)
            finishNewer()
            server.scheduler.performOneTick()
            assertEquals(expectedTitle, title(viewer))

            confirmWithDifferentItems()
            val finishFirst = startRequest()
            finishFirst()
            server.scheduler.performOneTick()
            assertEquals(expectedTitle, title(viewer))
            val newerView = viewer.openInventory
            completeRestore()
            assertSame(newerView, viewer.openInventory, expectedTitle)
        }

        confirmWithDifferentItems()
        viewer.closeInventory()
        val closed = viewer.openInventory
        completeRestore()
        assertSame(closed, viewer.openInventory)

        confirmWithDifferentItems()
        val denied = viewer.openInventory
        access.setPermission(InventoryAdminMenu.HISTORY_PERMISSION, false)
        backups.last().second.complete(OptionalLong.of(60))
        server.scheduler.performOneTick()
        assertSame(denied, viewer.openInventory)
        assertEquals(Material.EMERALD, player.inventory.getItem(0)?.type)
        assertTrue(generateSequence(viewer::nextMessage).any {
            it.startsWith("Restore stopped. Restoring requires both inventory history and inventory edit permissions.")
        })

        access.setPermission(InventoryAdminMenu.HISTORY_PERMISSION, true)
        confirmWithDifferentItems()
        assertTrue(viewer.disconnect())
        val replacement = PlayerMock(server, viewer.name, viewer.uniqueId)
        server.addPlayer(replacement)
        replacement.addAttachment(multiverseInventories, InventoryAdminMenu.HISTORY_PERMISSION, true)
        replacement.addAttachment(multiverseInventories, InventoryCommands.MODIFY_PERMISSION, true)
        val replacementView = replacement.openInventory
        backups.last().second.complete(OptionalLong.of(61))
        server.scheduler.performOneTick()
        assertSame(replacementView, replacement.openInventory)
        assertEquals(Material.EMERALD, player.inventory.getItem(0)?.type)
        assertNull(viewer.nextMessage())
        assertNull(replacement.nextMessage())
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
    fun `snapshot details distinguish missing and empty main inventory`() {
        val source = server.addPlayer("Source")
        val viewer = server.addPlayer("Viewer")
        viewer.isOp = true
        source.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
        source.inventory.helmet = ItemStack.of(Material.IRON_HELMET)
        val entry = HistoryStore.Entry(42, source.uniqueId, source.name, source.world.name, "SURVIVAL",
            "{}", Instant.EPOCH, HistoryTrigger.MANUAL, 1)
        val menu = serviceLocator.getService(InventoryAdminMenu::class.java)
        fun show(vararg sections: HistoryInventory.Section) {
            val snapshot = HistoryInventory.capture(source, sections.toSet())
            menu.showInventory(viewer, entry, HistoryInventory.decode(HistoryInventory.FORMAT_VERSION, snapshot.encode())) {}
        }
        fun lore(slot: Int) = assertNotNull(viewer.openInventory.topInventory.getItem(slot)?.itemMeta?.lore())
            .map(PlainTextComponentSerializer.plainText()::serialize)

        show(HistoryInventory.Section.ARMOR)
        assertTrue("Main inventory: Not captured" in lore(49))
        assertTrue((0 until 36).all { viewer.openInventory.topInventory.getItem(it) == null })
        assertEquals(Material.IRON_HELMET, viewer.openInventory.topInventory.getItem(36)?.type)
        assertEquals(listOf("Empty"), lore(37))
        assertEquals(listOf("Not captured"), lore(40))

        show(HistoryInventory.Section.INVENTORY)
        assertTrue("Main inventory: Captured" in lore(49))
        assertEquals(ItemStack.of(Material.DIAMOND, 3), viewer.openInventory.topInventory.getItem(27))

        source.inventory.setItem(0, null)
        show(HistoryInventory.Section.INVENTORY)
        assertTrue("Main inventory: Captured" in lore(49))
        assertTrue((0 until 36).all { viewer.openInventory.topInventory.getItem(it) == null })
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
        assertEquals(Material.BARRIER, enderChest.getItem(33)?.type)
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
