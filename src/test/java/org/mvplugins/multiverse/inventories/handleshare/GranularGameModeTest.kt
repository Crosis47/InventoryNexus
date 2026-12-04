package org.mvplugins.multiverse.inventories.handleshare

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.damage.DamageSource
import org.bukkit.damage.DamageType
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.inventory.ItemStack
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.event.GameModeChangeShareHandlingEvent
import org.mvplugins.multiverse.inventories.event.WorldChangeShareHandlingEvent
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GranularGameModeTest : TestWithMockBukkit() {

    private lateinit var config: InventoriesConfig

    @BeforeTest
    fun configure() {
        listOf("world", "survival_nether", "creative", "isolated", "hub").forEach { server.addSimpleWorld(it) }
        writeResourceToConfigFile("/gameplay/granular_gamemode_groups.yml", "groups.yml")
        multiverseInventories.reloadConfig()
        config = serviceLocator.getService(InventoriesConfig::class.java)
        config.setEnableGamemodeShareHandling(true).get()
        config.setGamemodeShares(listOf("loc")).get()
        config.setActiveOptionalShares(Sharables.fromSharables(Sharables.LAST_LOCATION)).get()
        config.setUseOptionalsForUngroupedWorlds(false).get()
    }

    @Test
    fun `Creative and Survival keep separate items and the exact live position`() {
        val world = server.getWorld("world")!!
        val hub = server.getWorld("hub")!!
        val player = server.addPlayer("Admin")
        val locationA = Location(world, 7.5, 65.0, -3.0, 90f, -20f)
        val locationB = Location(world, -1.25, 66.0, 9.75, -40f, 30f)
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val oldCreative = data.getPlayerProfile(ProfileKey.of(ContainerType.GROUP, "survival", ProfileTypes.CREATIVE, player)).join()
        oldCreative.set(Sharables.LAST_LOCATION, Location(world, 100.0, 80.0, 100.0))
        data.updatePlayerProfile(oldCreative).join()

        player.teleport(locationA.clone())
        player.inventory.setItem(0, ItemStack.of(Material.STONE))
        player.gameMode = GameMode.CREATIVE
        assertLocationEquals(locationA, player.location)
        assertTrue(player.inventory.getItem(0)?.isEmpty ?: true)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND_BLOCK))
        player.teleport(locationB.clone())
        player.gameMode = GameMode.SURVIVAL
        assertLocationEquals(locationB, player.location)
        assertEquals(Material.STONE, player.inventory.getItem(0)?.type)
        player.gameMode = GameMode.CREATIVE
        assertEquals(Material.DIAMOND_BLOCK, player.inventory.getItem(0)?.type)

        player.teleport(hub.spawnLocation)
        for (type in listOf(ProfileTypes.SURVIVAL, ProfileTypes.CREATIVE)) {
            val saved = SingleShareReader.of(multiverseInventories, player, world.name, type, Sharables.LAST_LOCATION).read().join()
            assertLocationEquals(locationB, saved)
        }
        player.teleport(world.spawnLocation)
        assertLocationEquals(locationB, player.location)
    }

    @Test
    fun `Group overrides preserve all or empty rules and stay scoped to that group`() {
        val player = server.addPlayer("Admin")
        player.teleport(server.getWorld("creative")!!.spawnLocation)
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND))
        player.gameMode = GameMode.CREATIVE
        assertEquals(Material.DIAMOND, player.inventory.getItem(0)?.type)
        player.teleport(server.getWorld("isolated")!!.spawnLocation)
        assertTrue(player.inventory.getItem(0)?.isEmpty ?: true)

        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        groups.updateGroup(groups.getGroup("isolated"))
        groups.load().get()
        assertEquals(emptyList(), groups.getGroup("isolated").gamemodeShares.orElseThrow())
        assertTrue(groups.getGroup("survival").gamemodeShares.isEmpty)

        val ownership = serviceLocator.getService(ProfileOwnership::class.java)
        val group = ProfileKey.of(ContainerType.GROUP, "isolated", ProfileTypes.CREATIVE, player)
        val world = ProfileKey.of(ContainerType.WORLD, "isolated", ProfileTypes.CREATIVE, player)
        assertEquals(group, ownership.resolve(group, Sharables.LAST_LOCATION))
        assertEquals(ProfileTypes.SURVIVAL, ownership.resolve(world, Sharables.LAST_LOCATION).profileType)
        assertEquals(world, ownership.resolve(world, Sharables.INVENTORY))
    }

    @Test
    fun `A world enforced mode uses the outgoing mode and the destination mode once`() {
        val player = server.addPlayer("Admin")
        val origin = server.getWorld("world")!!
        val destination = server.getWorld("isolated")!!
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val destinationKey = ProfileKey.of(ContainerType.GROUP, "isolated", ProfileTypes.CREATIVE, player)
        val destinationProfile = data.getPlayerProfile(destinationKey).join()
        destinationProfile.set(Sharables.INVENTORY, arrayOf(ItemStack.of(Material.GOLD_BLOCK)))
        data.updatePlayerProfile(destinationProfile).join()
        player.teleport(origin.spawnLocation)
        player.inventory.setItem(0, ItemStack.of(Material.STONE))
        var modeEvents = 0
        var worldEvents = 0
        server.pluginManager.registerEvents(object : Listener {
            @EventHandler(priority = EventPriority.LOW)
            fun enforce(event: PlayerChangedWorldEvent) {
                if (event.player.world == destination) event.player.gameMode = GameMode.CREATIVE
            }

            @EventHandler
            fun onMode(event: GameModeChangeShareHandlingEvent) { modeEvents++ }

            @EventHandler
            fun onWorld(event: WorldChangeShareHandlingEvent) { worldEvents++ }
        }, multiverseInventories)
        player.teleport(destination.spawnLocation)
        assertEquals(GameMode.CREATIVE, player.gameMode)
        assertEquals(Material.GOLD_BLOCK, player.inventory.getItem(0)?.type)
        assertEquals(0, modeEvents)
        assertEquals(1, worldEvents)
        val previous = ProfileKey.of(ContainerType.GROUP, "survival", ProfileTypes.SURVIVAL, player)
        assertEquals(Material.STONE, data.getPlayerProfile(previous).join().get(Sharables.INVENTORY)[0].type)
    }

    @Test
    fun `Aliases exclusions and optional shares are honored`() {
        val rules = ProfileOwnership.resolveRules(listOf("everything", "-loc", "-health"))
        assertTrue(rules.contains(Sharables.INVENTORY))
        assertFalse(rules.contains(Sharables.LAST_LOCATION))
        assertFalse(rules.contains(Sharables.HEALTH))
        assertFalse(rules.contains(Sharables.ECONOMY))
    }

    @Test
    fun `All four modes retain their inventories without moving the player`() {
        val player = server.addPlayer("Admin")
        val a = Location(player.world, 8.25, 65.0, 7.5, 31f, 18f)
        val itemsByMode = linkedMapOf(
            GameMode.SURVIVAL to Material.STONE,
            GameMode.CREATIVE to Material.DIAMOND_BLOCK,
            GameMode.ADVENTURE to Material.IRON_BLOCK,
            GameMode.SPECTATOR to Material.GOLD_BLOCK,
        )
        player.teleport(a)
        for ((mode, material) in itemsByMode) {
            player.gameMode = mode
            player.inventory.setItem(0, ItemStack.of(material))
        }
        for ((mode, material) in itemsByMode) {
            player.gameMode = mode
            assertEquals(material, player.inventory.getItem(0)?.type)
            assertLocationEquals(a, player.location)
        }
    }

    @Test
    fun `Death in a separate mode clears the shared last location`() {
        val player = server.addPlayer("Admin")
        config.setResetLastLocationOnDeath(true).get()
        player.gameMode = GameMode.CREATIVE
        val location = Location(player.world, 8.25, 65.0, 7.5, 31f, 18f)
        SingleShareWriter.of(multiverseInventories, player, Sharables.LAST_LOCATION).write(location, true).join()

        val event = PlayerDeathEvent(player, DamageSource.builder(DamageType.GENERIC).build(), mutableListOf(), 0, null, false)
        server.pluginManager.callEvent(event)

        for (mode in listOf(ProfileTypes.SURVIVAL, ProfileTypes.CREATIVE)) {
            assertNull(SingleShareReader.of(multiverseInventories, player, player.world.name, mode, Sharables.LAST_LOCATION).read().join())
        }
    }

    @Test
    fun `A cancelled mode change leaves inventory alone`() {
        val player = server.addPlayer("Admin")
        player.inventory.setItem(0, ItemStack.of(Material.STONE))
        server.pluginManager.registerEvents(object : Listener {
            @EventHandler
            fun cancel(event: PlayerGameModeChangeEvent) { event.isCancelled = true }
        }, multiverseInventories)
        player.gameMode = GameMode.CREATIVE
        assertEquals(GameMode.SURVIVAL, player.gameMode)
        assertEquals(Material.STONE, player.inventory.getItem(0)?.type)
    }
}
