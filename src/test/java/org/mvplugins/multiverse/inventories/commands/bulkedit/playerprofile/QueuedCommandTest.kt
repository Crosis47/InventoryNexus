package org.mvplugins.multiverse.inventories.commands.bulkedit.playerprofile

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Chunk
import org.bukkit.GameMode
import org.bukkit.WorldCreator
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.commands.AbstractCommandTest
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.dataimport.AbstractDataImporter
import org.mvplugins.multiverse.inventories.dataimport.DataImportManager
import org.mvplugins.multiverse.inventories.event.ReadOnlyShareHandlingEvent
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload
import org.mvplugins.multiverse.inventories.mock.MVWorldMock
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.PlayerInventoryCheckpoints
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditCreator
import org.mvplugins.multiverse.inventories.profile.bulkedit.BulkEditResult.Status
import org.mvplugins.multiverse.inventories.profile.bulkedit.PlayerProfilesPayload
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QueuedCommandTest : AbstractCommandTest() {

    @Test
    fun `migration reports provider availability and imports only after confirmation`() {
        player.isOp = true
        assertTrue(server.dispatchCommand(player, "inventorynexus migrate MultiInv"))
        assertTrue(messages().any { it.contains("No enabled InventoryNexus importers") })

        var imports = 0
        val importer = object : AbstractDataImporter() {
            override fun getPluginName() = "FixtureImporter"
            override fun getPluginClass() = multiverseInventories.javaClass
            override fun importData() = importData(false)
            override fun doDataImport() { imports++ }
        }
        serviceLocator.getService(DataImportManager::class.java).register(importer, false)
        assertTrue(server.dispatchCommand(player, "inventorynexus migrate FixtureImporter"))
        assertTrue(messages().any { it.contains("FixtureImporter is disabled") })

        assertTrue(importer.enable(multiverseInventories))
        assertTrue(server.dispatchCommand(player, "inventorynexus migrate MultiInv"))
        assertTrue(messages().any { it.contains("No InventoryNexus importer is registered for MultiInv") })
        val code = queueCommand("migrate FixtureImporter")
        assertEquals(0, imports)
        confirm(code)
        assertEquals(1, imports)
        assertTrue(messages().any { it.contains("Successfully imported data from FixtureImporter") })
    }

    @Test
    fun `confirmed delete refreshes only the owner that is active when the refresh runs`() {
        player.isOp = true
        val checkpoints = serviceLocator.getService(PlayerInventoryCheckpoints::class.java)
        val from = player.world
        val destination = server.addSimpleWorld("bulk-destination")
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val key = ProfileKey.of(ContainerType.WORLD, destination.name, ProfileTypes.getDefault(), player)
        data.updatePlayerProfile(PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 12.0) }).join()

        val command = "bulkedit playerprofile delete hit_points ${player.name} world=${destination.name} ${key.profileType.name}"
        confirm(queueCommand(command))
        assertTrue(player.teleport(destination.spawnLocation))
        assertEquals(destination.name, checkpoints.activeOwner(player).world())
        player.health = 9.0
        val output = messages().toMutableList()
        assertFalse(output.any { it.contains("Successfully processed") })
        tickUntil {
            output += messages()
            output.any { it.contains("Successfully processed 1 targets.") }
        }
        assertEquals(20.0, player.health)

        confirm(queueCommand(command))
        assertTrue(player.teleport(from.spawnLocation))
        assertEquals(from.name, checkpoints.activeOwner(player).world())
        player.health = 8.0
        tickUntil { messages().any { it.contains("Successfully processed 1 targets.") } }
        assertEquals(8.0, player.health)
    }

    @Test
    fun `synchronous storage failure is counted and later targets still finish`() {
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val creator = serviceLocator.getService(BulkEditCreator::class.java)
        val valid = GlobalProfileKey.of(UUID.randomUUID(), "BulkValid")
        val conflict = GlobalProfileKey.of(UUID.randomUUID(), valid.playerName)
        val scope = ContainerKey.create(ContainerType.WORLD, "bulk-offline")
        val key = ProfileKey.of(ContainerType.WORLD, scope.dataName, ProfileTypes.getDefault(), valid)
        data.updatePlayerProfile(PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 12.0) }).join()
        val result = creator.playerProfileClear(PlayerProfilesPayload(arrayOf(conflict, valid), arrayOf(scope),
            arrayOf(ProfileTypes.getDefault()), false)).execute()
        tickUntil(result::isDone)
        assertEquals(listOf(Status.STORAGE_FAILED, Status.STORED), result.join().outcomes.map { it.status() })
        assertEquals(1, result.join().successCount)
        assertEquals(1, result.join().failureCount)
        assertTrue(data.findPlayerProfile(key).join().isEmpty)
    }

    @Test
    fun `vetoed refresh is reported separately from its committed storage change`() {
        player.isOp = true
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val key = ProfileKey.of(ContainerType.WORLD, player.world.name, ProfileTypes.getDefault(), player)
        data.updatePlayerProfile(PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 12.0) }).join()
        player.health = 9.0
        server.pluginManager.registerEvents(object : Listener {
            @EventHandler
            fun veto(event: ReadOnlyShareHandlingEvent) {
                if (event.player == player) event.isCancelled = true
            }
        }, multiverseInventories)
        confirm(queueCommand("bulkedit playerprofile delete hit_points ${player.name} world=${player.world.name} ${key.profileType.name}"))
        val output = messages().toMutableList()
        tickUntil {
            output += messages()
            output.any { it.contains("Storage succeeded for 1 targets whose live refresh") }
        }
        assertTrue(output.any { it.contains("Successfully processed 0 targets.") })
        assertEquals(9.0, player.health)
        assertNull(data.getPlayerProfile(key).join().get(Sharables.HEALTH))
    }

    @Test
    fun `clone waits for a last-location refresh and rechecks the owner before teleporting`() {
        player.isOp = true
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.setEnableGamemodeShareHandling(true).get()
        config.setUseOptionalsForUngroupedWorlds(true).get()
        config.setActiveOptionalShares(Sharables.fromSharables(Sharables.LAST_LOCATION)).get()
        val source = server.addSimpleWorld("bulk-location-source")
        var requested = false
        val loaded = CompletableFuture<Chunk>()
        val destination = object : MVWorldMock(WorldCreator("bulk-location-target")) {
            override fun getChunkAtAsync(x: Int, z: Int, generate: Boolean, urgent: Boolean): CompletableFuture<Chunk> {
                requested = true
                return loaded
            }
        }
        server.addWorld(destination)
        assertTrue(player.teleport(destination.spawnLocation))
        val original = player.location
        val saved = original.clone().add(8.0, 0.0, 0.0)
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val sourceKey = ProfileKey.of(ContainerType.WORLD, source.name, ProfileTypes.SURVIVAL, player)
        val targetKey = sourceKey.forContainer(ContainerKey.create(ContainerType.WORLD, destination.name))
        val owners = serviceLocator.getService(ProfileOwnership::class.java).policy()
        assertEquals(targetKey, owners.owners(player, destination.name, GameMode.SURVIVAL, false)[Sharables.LAST_LOCATION]?.last())
        data.updatePlayerProfile(PlayerProfile.newProfile(sourceKey).apply { set(Sharables.LAST_LOCATION, saved) }).join()
        data.updatePlayerProfile(PlayerProfile.newProfile(targetKey).apply { set(Sharables.HEALTH, 18.0) }).join()
        assertNotNull(data.findPlayerProfile(sourceKey).join().orElseThrow().get(Sharables.LAST_LOCATION))
        confirm(queueCommand("bulkedit playerprofile clone-world-group ${player.name} world=${source.name} world=${destination.name} survival"))
        tickUntil {
            val output = messages()
            assertFalse(output.any { it.contains("Bulk edit action completed") }, output.toString())
            requested
        }
        val stored = data.getPlayerProfile(targetKey).join()
        assertEquals(saved.x, assertNotNull(stored.get(Sharables.LAST_LOCATION)).x)

        player.gameMode = GameMode.CREATIVE
        assertEquals(GameMode.CREATIVE, serviceLocator.getService(PlayerInventoryCheckpoints::class.java).activeOwner(player).mode())
        loaded.complete(destination.getChunkAt(saved))
        assertTrue(messages().any { it.contains("Storage succeeded for 1 targets whose live refresh") })
        assertLocationEquals(original, player.location)
    }

    private fun tickUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!done()) {
            assertTrue(System.nanoTime() < deadline, "Bulk edit did not finish")
            server.scheduler.performOneTick()
            Thread.sleep(2)
        }
    }

    @Test
    fun `every queue producer checks its current originating permission`() {
        val data = serviceLocator.getService(ProfileDataSource::class.java)
        val target = server.addPlayer("Target")
        for ((owner, world) in listOf(player to "source", target to "destination")) {
            val key = GlobalProfileKey.of(owner.uniqueId, owner.name)
            val profile = PlayerProfile.newProfile(
                ProfileKey.of(ContainerType.WORLD, world, ProfileTypes.SURVIVAL, key.playerUUID, key.playerName)
            )
            profile.set(Sharables.HEALTH, 10.0)
            data.updatePlayerProfile(profile).join()
        }
        createGroup("queued")

        var imports = 0
        val importer = object : AbstractDataImporter() {
            override fun getPluginName() = "FixtureImporter"
            override fun getPluginClass() = multiverseInventories.javaClass
            override fun doDataImport() { imports++ }
        }
        assertTrue(importer.enable(multiverseInventories))
        serviceLocator.getService(DataImportManager::class.java).register(importer, false)

        // This producer has no service registration in production. Register it only in the fixture.
        val commands = serviceLocator.getService(MVCommandManager::class.java)
        val queue = serviceLocator.getService(CommandQueueManager::class.java)
        commands.registerCommand(MigratePlayerNameCommand(queue, data))

        val name = player.name
        val producers = mapOf(
            "delete-group queued" to "inventorynexus.deletegroup",
            "migrate FixtureImporter" to "inventorynexus.migrate",
            "bulkedit globalprofile clear $name" to "inventorynexus.bulkedit",
            "bulkedit globalprofile modify last-world source $name" to "inventorynexus.bulkedit",
            "bulkedit playerprofile clear $name @all" to "inventorynexus.bulkedit",
            "bulkedit playerprofile clone-player $name Target @all" to "inventorynexus.bulkedit",
            "bulkedit playerprofile clone-world-group $name world=source world=destination" to "inventorynexus.bulkedit",
            "bulkedit playerprofile delete hit_points $name @all" to "inventorynexus.bulkedit",
            "bulkedit migrate inventory-serialization nbt" to "inventorynexus.bulkedit",
            "bulkedit migrate inventory-serialization bukkit" to "inventorynexus.bulkedit",
            "bulkedit migrate player-name $name NewName" to "inventorynexus.bulkedit"
        )

        player.isOp = false
        val grant = assertNotNull(player.addAttachment(multiverseInventories))
        for ((command, permission) in producers) {
            grant.setPermission(permission, true)
            val code = queueCommand(command)
            grant.setPermission(permission, false)
            assertFalse(player.hasPermission(permission))
            confirm(code)
            assertEquals(listOf("You no longer have permission to run that queued command."), messages(), command)

            grant.setPermission(permission, true)
            confirm(code)
            assertEquals(listOf("No matching command is queued for you."), messages(), command)
            grant.unsetPermission(permission)
        }
        assertEquals(0, imports)
        assertNotNull(groups().getGroup("queued"))
    }

    @Test
    fun `authorized sender confirms a group deletion once and another sender cannot consume it`() {
        createGroup("queued")
        player.isOp = true
        val other = server.addPlayer("Other").apply { isOp = true }
        messages(other)

        val code = queueCommand("delete-group queued")
        confirm(code, other)
        assertEquals(listOf("No matching command is queued for you."), messages(other))
        assertNotNull(groups().getGroup("queued"))

        confirm(code)
        assertContains(messages(), "Successfully deleted group: queued!")
        assertNull(groups().getGroup("queued"))
        confirm(code)
        assertEquals(listOf("No matching command is queued for you."), messages())
    }

    @Test
    fun `confirmation expires after 30 seconds and disconnect clears the pending action`() {
        createGroup("queued")
        player.isOp = true

        val expiredCode = queueCommand("delete-group queued")
        server.scheduler.performTicks(600)
        assertContains(messages(), "Your queued command has expired.")
        confirm(expiredCode)
        assertEquals(listOf("No matching command is queued for you."), messages())
        assertNotNull(groups().getGroup("queued"))

        val disconnectedCode = queueCommand("delete-group queued")
        assertTrue(player.disconnect())
        assertTrue(player.reconnect())
        messages()
        confirm(disconnectedCode)
        assertEquals(listOf("No matching command is queued for you."), messages())
        assertNotNull(groups().getGroup("queued"))
    }

    @Test
    fun `replacement invalidates the previous code even when both payloads generate the same code`() {
        player.isOp = true
        val issuer = serviceLocator.getService(MVCommandManager::class.java).getCommandIssuer(player)
        val queue = serviceLocator.getService(CommandQueueManager::class.java)
        val calls = mutableListOf<String>()
        val first = CommandQueuePayload.issuer(issuer, "inventorynexus.deletegroup").otp("123")
            .action { calls.add("first") }
        val replacement = CommandQueuePayload.issuer(issuer, "inventorynexus.deletegroup").otp("123")
            .action { calls.add("replacement") }

        queue.addToQueue(first)
        server.scheduler.performTicks(300)
        queue.addToQueue(replacement)
        assertNotEquals(first.otp(), replacement.otp())
        messages()
        confirm(first.otp())
        assertEquals(listOf("No matching command is queued for you."), messages())
        assertTrue(calls.isEmpty())

        server.scheduler.performTicks(300)
        confirm(replacement.otp())
        assertEquals(listOf("replacement"), calls)
    }

    private fun groups() = serviceLocator.getService(WorldGroupManager::class.java)

    private fun createGroup(name: String) {
        groups().newEmptyGroup(name).addWorld(name)
    }

    private fun queueCommand(command: String): String {
        messages()
        assertTrue(server.dispatchCommand(player, "inventorynexus $command"))
        val output = messages()
        val prompt = Regex("Run /inventorynexus confirm (\\d+) within 30 seconds\\.")
        return assertNotNull(output.firstNotNullOfOrNull(prompt::matchEntire),
            "Expected a confirmation prompt for $command, got $output").groupValues[1]
    }

    private fun confirm(code: String, sender: PlayerMock = player) {
        assertTrue(server.dispatchCommand(sender, "in confirm $code"))
    }

    private fun messages(sender: PlayerMock = player): List<String> =
        generateSequence { sender.nextComponentMessage() }.map(PlainTextComponentSerializer.plainText()::serialize).toList()
}
