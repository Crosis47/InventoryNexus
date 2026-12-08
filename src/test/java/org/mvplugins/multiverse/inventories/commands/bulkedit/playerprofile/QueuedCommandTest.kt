package org.mvplugins.multiverse.inventories.commands.bulkedit.playerprofile

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.mockbukkit.mockbukkit.entity.PlayerMock
import org.mvplugins.multiverse.inventories.commands.AbstractCommandTest
import org.mvplugins.multiverse.inventories.dataimport.AbstractDataImporter
import org.mvplugins.multiverse.inventories.dataimport.DataImportManager
import org.mvplugins.multiverse.inventories.internal.command.MVCommandManager
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueueManager
import org.mvplugins.multiverse.inventories.internal.command.queue.CommandQueuePayload
import org.mvplugins.multiverse.inventories.profile.ProfileDataSource
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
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
