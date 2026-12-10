package org.mvplugins.multiverse.inventories.history

import net.minidev.json.JSONValue
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.internal.inject.PluginServiceLocator
import org.mvplugins.multiverse.inventories.profile.InventoryProfileChange
import org.mvplugins.multiverse.inventories.view.InventoryCommands
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.OptionalLong
import java.util.concurrent.CompletableFuture
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class RecordingHistory(locator: PluginServiceLocator) {
    val history = locator.getService(InventoryHistory::class.java)
    private val restore = locator.getService(SnapshotRestore::class.java)
    private val captures = mutableListOf<HistoryStore.Snapshot>()

    init {
        val store = Proxy.newProxyInstance(HistoryStore::class.java.classLoader, arrayOf(HistoryStore::class.java)) { _, method, args ->
            check(method.name == "record")
            val capture = args[0] as HistoryStore.Capture
            val id = captures.size + 1L
            val entry = HistoryStore.Entry(id, capture.player(), capture.name(), capture.world(), capture.mode(),
                capture.owners(), capture.capturedAt(), capture.trigger(), capture.occupiedSlots())
            captures.add(HistoryStore.Snapshot(entry, capture.formatVersion(), capture.dataVersion(), "", capture.payload()))
            CompletableFuture.completedFuture(OptionalLong.of(id))
        }
        InventoryHistory::class.java.getDeclaredField("store").apply { isAccessible = true }.set(history, store)
        InventoryHistory::class.java.getDeclaredField("settings").apply { isAccessible = true }
            .set(history, HistorySettings(true, Duration.ZERO, Duration.ofDays(2), Duration.ofHours(1),
                HistoryTrigger.entries.toSet()))
    }

    fun capture(player: Player, trigger: HistoryTrigger = HistoryTrigger.MANUAL): HistoryStore.Snapshot {
        val id = history.capture(player, trigger).join().orElseThrow()
        return captures.single { it.entry().id() == id }
    }

    fun latest(player: Player, trigger: HistoryTrigger): HistoryStore.Snapshot =
        captures.last { it.entry().player() == player.uniqueId && it.entry().trigger() == trigger }

    fun item(snapshot: HistoryStore.Snapshot, section: String = "INVENTORY", slot: Int = 0): ItemStack? =
        decode(snapshot).copyItem(HistoryInventory.Section.valueOf(section), slot)

    fun owners(snapshot: HistoryStore.Snapshot) = JSONValue.parse(snapshot.entry().owners()) as Map<*, *>

    fun assertDestinationRestoreRefused(viewer: Player, row: HistoryStore.Snapshot) {
        assertTrue(viewer.hasPermission(InventoryCommands.MODIFY_PERMISSION))
        val contents = decode(row)
        assertFalse(restore.canOffer(viewer, row.entry(), contents))
        val error = assertFailsWith<InventoryProfileChange.Refused> { restore.prepare(viewer, row.entry(), contents) }
        assertTrue(error.message.orEmpty().contains("same profile owners"))
    }

    private fun decode(snapshot: HistoryStore.Snapshot) =
        HistoryInventory.decode(snapshot.formatVersion(), snapshot.payload())
}
