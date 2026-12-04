package org.mvplugins.multiverse.inventories.history

import org.bukkit.Material
import org.bukkit.enchantments.Enchantment
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.Damageable
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HistoryInventoryComparisonTest : TestWithMockBukkit() {

    @Test
    fun `moving and splitting the same items only changes their slot layout`() {
        val player = server.addPlayer()
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 8))
        val sections = setOf(HistoryInventory.Section.INVENTORY)
        val before = HistoryInventory.capture(player, sections).detached()

        player.inventory.clear(0)
        player.inventory.setItem(1, ItemStack.of(Material.DIAMOND, 3))
        player.inventory.setItem(2, ItemStack.of(Material.DIAMOND, 5))

        val after = HistoryInventory.capture(player, sections)
        assertEquals(listOf("inventory: same items and quantities, different slot layout."), before.compareTo(after))
        assertEquals(listOf("No inventory differences."), after.compareTo(after))
    }

    @Test
    fun `comparison shows net quantities and item data changes within a slot`() {
        val player = server.addPlayer()
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 4))
        player.inventory.setItem(1, ItemStack.of(Material.PAPER))
        player.inventory.setItem(2, ItemStack.of(Material.IRON_PICKAXE))
        val sections = setOf(HistoryInventory.Section.INVENTORY)
        val before = HistoryInventory.capture(player, sections).detached()

        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 6))
        player.inventory.clear(1)
        player.inventory.setItem(3, ItemStack.of(Material.STICK))
        val pickaxe = ItemStack.of(Material.IRON_PICKAXE)
        val meta = pickaxe.itemMeta as Damageable
        meta.damage = 12
        meta.addEnchant(Enchantment.UNBREAKING, 1, false)
        pickaxe.itemMeta = meta
        player.inventory.setItem(2, pickaxe)

        val result = before.compareTo(HistoryInventory.capture(player, sections))
        assertTrue(result.any { it.contains("diamond  4 -> 6") }, result.toString())
        assertTrue(result.any { it.contains("paper  1 -> 0") }, result.toString())
        assertTrue(result.any { it.contains("stick  0 -> 1") }, result.toString())
        assertTrue(result.any { it.contains("iron_pickaxe (damage 12, minecraft:unbreaking 1)  0 -> 1") }, result.toString())
        assertTrue(result.any { it.contains("inventory[2]  Item data differs") }, result.toString())
    }
}
