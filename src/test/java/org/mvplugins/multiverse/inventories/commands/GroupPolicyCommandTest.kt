package org.mvplugins.multiverse.inventories.commands

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.share.Sharables

class GroupPolicyCommandTest : AbstractCommandTest() {
    @Test
    fun `Commands reject a live owner change before saving and permit harmless settings`() {
        val world = player.world.name
        val file = File(multiverseInventories.dataFolder, "groups.yml")
        val original = "groups: {owner: {worlds: [$world], shares: [all]}, other: {worlds: [unloaded]}}\n"
        file.writeText(original)
        // Set the managed policy before this fixture's player joins under it.
        assertTrue(player.disconnect())
        multiverseInventories.reloadConfig()
        assertTrue(player.reconnect())
        player.gameMode = GameMode.CREATIVE
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 3))
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        assertTrue(config.setEnableGamemodeShareHandling(true).isFailure)
        server.dispatchCommand(console, "inventorynexus config enable-gamemode-share-handling true")
        server.dispatchCommand(console, "inventorynexus remove-worlds owner $world")
        server.dispatchCommand(console, "inventorynexus add-shares other inventory")
        assertFalse(config.enableGamemodeShareHandling)
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        assertEquals("owner", groups.getGroupsForWorld(world).single().name)
        assertTrue(groups.getGroup("other").isSharing(Sharables.INVENTORY))
        assertEquals(3, player.inventory.getItem(0)!!.amount)
        assertTrue(generateSequence { console.nextMessage() }.any { it.contains("Inventory ownership would change") })
        assertTrue(config.setEnableBypassPermissions(true).isSuccess)
        assertTrue(config.enableBypassPermissions)
    }
}
