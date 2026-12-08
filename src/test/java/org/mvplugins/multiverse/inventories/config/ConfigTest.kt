package org.mvplugins.multiverse.inventories.config

import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import java.io.File
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.mvplugins.multiverse.inventories.profile.group.GroupPolicyException
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager

class ConfigTest : TestWithMockBukkit() {

    private lateinit var config : InventoriesConfig
    private lateinit var configFile : File

    @BeforeTest
    fun setUp() {
        configFile = File(Path.of(multiverseInventories.dataFolder.absolutePath, "config.yml").absolutePathString())
        if (configFile.exists()) configFile.delete()

        config = serviceLocator.getActiveService(InventoriesConfig::class.java).takeIf { it != null } ?: run {
            throw IllegalStateException("InventoriesConfig is not available as a service") }

        assertTrue(config.load().isSuccess)
        assertTrue(config.save().isSuccess)
    }

    @Test
    fun `Config is fresh`() {
        assertConfigEquals("/config/fresh_config.yml", "config.yml")
    }

    @Test
    fun `Migrate from old config`() {
        writeResourceToConfigFile("/config/old_config.yml", "config.yml")
        assertTrue(config.load().isSuccess)
        assertTrue(config.save().isSuccess)
        assertConfigEquals("/config/migrated_config.yml", "config.yml")
    }

    @Test
    fun `Invalid fields in either file leave both effective policies active`() {
        val groupsFile = File(multiverseInventories.dataFolder, "groups.yml")
        groupsFile.writeText("groups: {original: {worlds: [unloaded]}}\n")
        multiverseInventories.reloadConfig()
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        configFile.writeText("share-handling: {enable-gamemode-share-handling: true}\n")
        val invalidGroups = "groups: {first: {worlds: [unloaded]}, broken: {shares: [inventroy]}}\n"
        groupsFile.writeText(invalidGroups)
        assertTrue(assertFailsWith<GroupPolicyException> { multiverseInventories.reloadConfig() }
            .message!!.contains("groups.broken.shares[0]"))
        assertFalse(config.enableGamemodeShareHandling)
        assertEquals(listOf("original"), groups.groups.map { it.name })
        assertEquals(invalidGroups, groupsFile.readText())

        groupsFile.writeText("groups: {}\n")
        val invalidConfig = "share-handling: {enable-gamemode-share-handling: {bad: true}}\n"
        configFile.writeText(invalidConfig)
        assertTrue(assertFailsWith<GroupPolicyException> { multiverseInventories.reloadConfig() }
            .message!!.contains("share-handling.enable-gamemode-share-handling"))
        assertEquals(invalidConfig, configFile.readText())
        assertFalse(config.enableGamemodeShareHandling)
        assertEquals(listOf("original"), groups.groups.map { it.name })
    }

    @Test
    fun `Legacy groups migrate without requiring the configured worlds to be loaded`() {
        File(multiverseInventories.dataFolder, "groups.yml").delete()
        configFile.writeText(getResourceAsText("/config/old_config.yml") +
            "\ngroups: {legacy: {worlds: [not_loaded], shares: [everything, '-inventory']}}\n")
        multiverseInventories.reloadConfig()
        val groups = serviceLocator.getService(WorldGroupManager::class.java)
        assertEquals(setOf("not_loaded"), groups.getGroup("legacy").configWorlds)
        assertFalse(groups.getGroup("legacy").isSharing(org.mvplugins.multiverse.inventories.share.Sharables.INVENTORY))
        assertTrue(config.enableGamemodeShareHandling)
        assertTrue(groups.load().isSuccess)
        assertEquals("legacy", groups.getGroupsForWorld("not_loaded").single().name)
    }

    @Test
    fun `Direct config property lists cannot be changed after validation`() {
        val submitted = mutableListOf("last_location")
        config.stringPropertyHandle.setProperty("gamemode-shares", submitted).get()
        submitted.add("inventory")
        assertEquals(listOf("last_location"), config.gamemodeShares)
    }
}
