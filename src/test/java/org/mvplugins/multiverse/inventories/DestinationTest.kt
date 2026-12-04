package org.mvplugins.multiverse.inventories

import org.bukkit.Location
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.destination.LastLocationService
import org.mvplugins.multiverse.inventories.handleshare.SingleShareWriter
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import kotlin.test.Test

class DestinationTest : TestWithMockBukkit() {

    @Test
    fun `Resolves an ungrouped destination using native world data`() {
        server.addSimpleWorld("world")
        val target = server.addSimpleWorld("target")
        val player = server.addPlayer("Benji_0224")
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.useOptionalsForUngroupedWorlds = true
        config.activeOptionalShares = Sharables.fromSharables(Sharables.LAST_LOCATION)
        val saved = Location(target, 3.25, 69.0, -5.75, 78.0f, -22.0f)
        SingleShareWriter.of(multiverseInventories, player, target.name, ProfileTypes.getDefault(), Sharables.LAST_LOCATION)
            .write(saved, true).join()

        val service = serviceLocator.getService(LastLocationService::class.java)
        assertLocationEquals(saved, service.resolve(player, target, target.spawnLocation))

        config.useOptionalsForUngroupedWorlds = false
        assertLocationEquals(target.spawnLocation, service.resolve(player, target, target.spawnLocation))
    }
}
