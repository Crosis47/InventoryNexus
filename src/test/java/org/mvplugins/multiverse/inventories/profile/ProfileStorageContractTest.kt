package org.mvplugins.multiverse.inventories.profile

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.event.GameModeChangeShareHandlingEvent
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileStorageContractTest : TestWithMockBukkit() {

    private lateinit var data: ProfileDataSource
    private lateinit var cache: ProfileCacheManager
    private val owner = GlobalProfileKey.of(UUID.randomUUID(), "StorageTest")

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `earlier JSON publications survive a failed later write and a retry replaces both`() {
        val first = world("batch-first")
        val second = world("batch-second")
        writeHealth(first, 4.0)
        writeHealth(second, 5.0)
        val protectedFile = path("worlds/batch-second/StorageTest.json")
        val original = Files.readString(protectedFile)
        val storage = serviceLocator.getService(FlatFileProfileStorage::class.java)
        val snapshots = listOf(first, second).map {
            PlayerProfile.newProfile(it.forProfileType(ProfileTypes.SURVIVAL)).apply { set(Sharables.HEALTH, 8.0) }
        }

        Files.setAttribute(protectedFile, "dos:readonly", true)
        try {
            assertFailsWith<CompletionException> { storage.writeProfiles(snapshots).join() }
            assertEquals(8.0, savedHealth(first))
            assertEquals(original, Files.readString(protectedFile))
        } finally {
            Files.setAttribute(protectedFile, "dos:readonly", false)
        }
        storage.writeProfiles(snapshots).join()
        assertEquals(8.0, savedHealth(first))
        assertEquals(8.0, savedHealth(second))
    }

    @Test
    fun `warm mode switches and return reads proceed while JSON publications are queued`() {
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.enableGamemodeShareHandling = true
        val player = server.addPlayer("QueueCustody")
        val file = path("worlds/${player.world.name}/${player.name}.json").toFile()
        val io = serviceLocator.getService(AsyncFileIO::class.java)
        val source = ProfileKey.of(ContainerType.WORLD, player.world.name, ProfileTypes.SURVIVAL, player)
        data.getPlayerProfile(source).join()
        data.getPlayerProfile(source.forProfileType(ProfileTypes.CREATIVE)).join()
        var firstSwitch = true
        server.pluginManager.registerEvents(object : Listener {
            @EventHandler
            fun onShare(event: GameModeChangeShareHandlingEvent) {
                if (firstSwitch) {
                    firstSwitch = false
                    Thread.sleep(60)
                }
            }
        }, multiverseInventories)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val preceding = io.queueFileAction(file) {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            player.inventory.setItem(0, ItemStack.of(Material.EMERALD, 3))
            val start = System.nanoTime()
            player.gameMode = GameMode.CREATIVE
            val elapsed = (System.nanoTime() - start) / 1_000_000.0
            println("Queued JSON mode event took $elapsed ms on the server thread")
            assertEquals(GameMode.CREATIVE, player.gameMode)
            assertTrue(player.inventory.getItem(0)?.isEmpty != false)
            assertTrue(DatabaseJournal(path("json-journal")).entries().isNotEmpty())
            assertFalse(file.exists())
            player.gameMode = GameMode.SURVIVAL
            assertEquals(GameMode.SURVIVAL, player.gameMode)
            assertEquals(3, player.inventory.getItem(0)?.amount)
            assertFalse(preceding.isDone)
        } finally {
            release.countDown()
            preceding.join()
        }
        io.queueFileAction(file) {}.get(5, TimeUnit.SECONDS)
        assertTrue(file.exists())
    }

    @Test
    fun `confirmed JSON checkpoints retry beside current reads`() {
        val scope = world("retry-queue")
        val storage = serviceLocator.getService(FlatFileProfileStorage::class.java)
        val key = scope.forProfileType(ProfileTypes.SURVIVAL)
        val target = path("worlds/retry-queue/StorageTest.json")
        Files.createDirectories(target)
        val snapshot = PlayerProfile.newProfile(key).apply { set(Sharables.HEALTH, 8.0) }
        val io = serviceLocator.getService(AsyncFileIO::class.java)

        storage.checkpointProfiles(listOf(snapshot)).join()
        val published = io.queueFileAction(target.toFile()) {}
        try {
            assertEquals(8.0, storage.readProfile(key).get(2, TimeUnit.SECONDS).orElseThrow().get(Sharables.HEALTH))
            assertFailsWith<java.util.concurrent.TimeoutException> { published.get(250, TimeUnit.MILLISECONDS) }
            assertEquals(1, DatabaseJournal(path("json-journal")).entries().size)
        } finally {
            Files.delete(target)
        }
        published.get(5, TimeUnit.SECONDS)
        assertEquals(8.0, savedHealth(scope))
        assertTrue(DatabaseJournal(path("json-journal")).entries().isEmpty())
    }

    @Test
    fun `JSON startup replays journal records and preserves unfamiliar fields`() {
        val scope = world("replay-queue")
        fixture("worlds/replay-queue/StorageTest.json", """{"SURVIVAL":{"stats":{"hp":"4.0","other":3},"unknown":"kept"}}""")
        val key = scope.forProfileType(ProfileTypes.SURVIVAL)
        val directory = path("json-journal")
        val journal = DatabaseJournal(directory)
        val row = DatabaseState.ProfileEdit(DatabaseState.Key.of(scope, key.profileType.name),
            PlayerProfileJsonSerializer.encodeRecord(mapOf("stats" to mapOf("hp" to "8.0"))))
        journal.append(DatabaseState.Edit(listOf(row), emptyList(), mapOf(owner.playerUUID to owner.playerName)))

        serviceLocator.getService(FlatFileProfileStorage::class.java).openJournal(directory, multiverseInventories.logger)
        assertEquals(8.0, savedHealth(scope))
        val document = Files.readString(path("worlds/replay-queue/StorageTest.json"))
        assertTrue(document.contains("other"))
        assertTrue(document.contains("kept"))
        assertTrue(journal.entries().isEmpty())
    }

    @BeforeTest
    fun services() {
        data = serviceLocator.getService(ProfileDataSource::class.java)
        cache = serviceLocator.getService(ProfileCacheManager::class.java)
    }

    @Test
    fun `missing storage is distinct from an editable empty profile`() {
        val scope = world("never-written")
        val key = scope.forProfileType(ProfileTypes.SURVIVAL)

        assertTrue(data.findPlayerProfile(key).join().isEmpty)
        assertTrue(data.listStoredProfileTypes(scope).join().isEmpty())
        assertNull(data.getPlayerProfile(key).join().get(Sharables.HEALTH))
        assertFalse(data.listContainerDataNames(ContainerType.WORLD).contains("never-written"))
        assertTrue(data.getExistingGlobalProfile(owner).join().isEmpty)
    }

    @Test
    fun `name hints resolve to a single UUID and world and group scopes stay separate`() {
        val world = world("same-scope")
        val group = ProfileScope.of(ContainerType.GROUP, "same-scope", owner)
        val original = world.forProfileType(ProfileTypes.SURVIVAL)
        writeHealth(world, 11.0)
        writeHealth(group, 7.0)

        serviceLocator.getService(PlayerNamesMapper::class.java).loadMap()
        val alternate = ProfileScope.of(ContainerType.WORLD, "same-scope",
            GlobalProfileKey.of(owner.playerUUID, "DifferentHint"))
        assertEquals(world, alternate)
        assertEquals(original, alternate.forProfileType(ProfileTypes.SURVIVAL))
        assertEquals(11.0, savedHealth(alternate))
        assertEquals(7.0, savedHealth(group))
        Files.writeString(path("worlds/same-scope/notes.txt"), "ignore")
        assertEquals(listOf("StorageTest"), data.listPlayerProfileNames(ContainerType.WORLD, "same-scope"))
        val other = ProfileScope.of(ContainerType.WORLD, "same-scope",
            GlobalProfileKey.of(UUID.randomUUID(), "storageTEST"))
        assertFailsWith<IllegalStateException> { data.getPlayerProfile(other.forProfileType(ProfileTypes.SURVIVAL)) }
    }

    @Test
    fun `overlapping first writes for a UUID use the same legacy file`() {
        val first = PlayerProfile.newProfile(world("parallel").forProfileType(ProfileTypes.SURVIVAL))
        first.set(Sharables.HEALTH, 5.0)
        val secondOwner = GlobalProfileKey.of(owner.playerUUID, "AnotherHint")
        val secondScope = ProfileScope.of(ContainerType.WORLD, "parallel", secondOwner)
        val second = PlayerProfile.newProfile(secondScope.forProfileType(ProfileTypes.CREATIVE))
        second.set(Sharables.HEALTH, 8.0)

        val firstWrite = data.updatePlayerProfile(first)
        val secondWrite = data.updatePlayerProfile(second)
        firstWrite.join()
        secondWrite.join()

        assertEquals(listOf("StorageTest"), data.listPlayerProfileNames(ContainerType.WORLD, "parallel"))
        assertEquals(listOf("CREATIVE", "SURVIVAL"), data.listStoredProfileTypes(secondScope).join())
    }

    @Test
    fun `selective clone and delete invalidate the target profile without changing unrelated modes`() {
        val source = world("source")
        val target = world("target")
        val survival = target.forProfileType(ProfileTypes.SURVIVAL)
        writeHealth(source, 7.0)
        writeHealth(target, 9.0)
        writeHealth(target, 12.0, creative = true)
        assertEquals(9.0, data.getPlayerProfile(survival).join().get(Sharables.HEALTH))

        val copying = data.clonePlayerProfiles(source, target, arrayOf(ProfileTypes.SURVIVAL))
        assertEquals(7.0, data.getPlayerProfile(survival).join().get(Sharables.HEALTH))
        copying.join()
        val deleting = data.deletePlayerProfiles(target, arrayOf(ProfileTypes.SURVIVAL))
        assertNull(data.getPlayerProfile(survival).join().get(Sharables.HEALTH))
        deleting.join()
        data.deletePlayerProfiles(target, emptyArray()).join()
        assertEquals(listOf("CREATIVE"), data.listStoredProfileTypes(target).join())
        assertEquals(7.0, savedHealth(source))
        assertEquals(12.0, data.findPlayerProfile(target.forProfileType(ProfileTypes.CREATIVE)).join()
            .orElseThrow().get(Sharables.HEALTH))
    }

    @Test
    fun `rewriting and cloning legacy JSON retains unknown mode and sharable data`() {
        val sourceFile = fixture("worlds/source/StorageTest.json", """
            {"SURVIVAL":{"stats":"{\"hp\":\"6.0\",\"customStat\":\"retained\"}","custom_share":{"key":8}},
             "CUSTOM_MODE":{"extra":"kept"}}
        """.trimIndent())
        val source = world("source")
        val target = world("target")
        assertEquals(6.0, savedHealth(source))
        writeHealth(source, 10.0)
        assertEquals(10.0, savedHealth(source))
        assertTrue(Files.readString(sourceFile).contains("customStat"))
        assertTrue(Files.readString(sourceFile).contains("custom_share"))

        data.clonePlayerProfiles(source, target).join()
        assertEquals(listOf("CUSTOM_MODE", "SURVIVAL"), data.listStoredProfileTypes(target).join())
        assertEquals(-1L, Files.mismatch(sourceFile, path("worlds/target/StorageTest.json")))
        data.deletePlayerProfiles(target).join()
        assertTrue(data.listStoredProfileTypes(target).join().isEmpty())
        assertTrue(Files.exists(sourceFile))
    }

    @Test
    fun `a write snapshots mutable inventory items before asynchronous persistence`() {
        val key = world("snapshot").forProfileType(ProfileTypes.SURVIVAL)
        val item = ItemStack.of(Material.DIAMOND, 3)
        val profile = PlayerProfile.newProfile(key)
        profile.set(Sharables.INVENTORY, arrayOf<ItemStack?>(item))
        val writing = data.updatePlayerProfile(profile)
        item.amount = 14

        writing.join()
        cache.clearAllCache()
        assertEquals(3, data.findPlayerProfile(key).join().orElseThrow().get(Sharables.INVENTORY)[0]!!.amount)
    }

    @Test
    fun `malformed data fails reads and writes without replacing the stored file`() {
        val malformed = "{ unclosed"
        val file = fixture("worlds/broken/StorageTest.json", malformed)
        val key = world("broken").forProfileType(ProfileTypes.SURVIVAL)
        assertFailsWith<CompletionException> { data.findPlayerProfile(key).join() }
        assertFailsWith<CompletionException> { data.getPlayerProfile(key).join() }
        assertFailsWith<CompletionException> { writeHealth(world("broken"), 5.0) }
        assertEquals(malformed, Files.readString(file))

        val badItem = fixture("worlds/broken-item/StorageTest.json", """
            {"SURVIVAL":{"inventoryContents":{"0":"*invalid base64*"}}}
        """.trimIndent())
        val brokenItemKey = world("broken-item").forProfileType(ProfileTypes.SURVIVAL)
        assertFailsWith<CompletionException> { data.findPlayerProfile(brokenItemKey).join() }
        assertTrue(Files.exists(badItem))
    }

    @Test
    fun `global metadata migrates a name keyed file and orders partial writes by UUID`() {
        val legacy = fixture("players/StorageTest.json", """
            {"playerData":{"lastKnownName":"StorageTest","lastWorld":"old-world","loadOnLogin":false,"extra":"retained"}}
        """.trimIndent())
        assertEquals("old-world", data.getExistingGlobalProfile(owner).join().get().lastWorld)
        val migrated = path("players/${owner.playerUUID}.json")
        assertFalse(Files.exists(legacy))

        val first = data.modifyGlobalProfile(owner) { it.setLastWorld("next-world").get() }
        val second = data.modifyGlobalProfile(GlobalProfileKey.of(owner.playerUUID, "OtherHint")) {
            it.setLoadOnLogin(true).get()
        }
        first.join()
        second.join()
        val saved = data.getExistingGlobalProfile(owner).join().get()
        assertEquals("next-world", saved.lastWorld)
        assertEquals(owner.playerUUID, saved.playerUUID)
        assertTrue(saved.shouldLoadOnLogin())
        assertTrue(Files.readString(migrated).contains("retained"))
    }

    @Test
    fun `legacy name migration preflights all scopes before moving any profile`() {
        val sourceWorld = fixture("worlds/rename/nested/Before.json", "{}")
        val sourceGroup = fixture("groups/rename/Before.json", "{}")
        val collision = fixture("groups/rename/After.json", "{}")
        assertFailsWith<IOException> { data.migratePlayerProfileName("Before", "After") }
        assertTrue(Files.exists(sourceWorld))
        assertTrue(Files.exists(sourceGroup))
        assertFalse(Files.exists(path("worlds/rename/nested/After.json")))

        Files.delete(collision)
        data.migratePlayerProfileName("Before", "After")
        assertFalse(Files.exists(sourceWorld))
        assertFalse(Files.exists(sourceGroup))
        assertTrue(Files.exists(path("worlds/rename/nested/After.json")))
        assertTrue(Files.exists(collision))
    }

    @Test
    fun `a corrupt destination mode leaves the player's current mode and inventory intact`() {
        val config = serviceLocator.getService(InventoriesConfig::class.java)
        config.enableGamemodeShareHandling = true
        val player = server.addPlayer("CorruptTest")
        val world = server.addSimpleWorld("broken-mode")
        assertTrue(player.teleport(world.spawnLocation))
        player.inventory.setItem(0, ItemStack.of(Material.DIAMOND, 5))
        val file = fixture("worlds/broken-mode/CorruptTest.json", """
            {"CREATIVE":{"inventoryContents":{"0":"*invalid base64*"}}}
        """.trimIndent())
        val before = Files.readString(file)
        cache.clearAllCache()

        player.gameMode = GameMode.CREATIVE

        assertEquals(GameMode.SURVIVAL, player.gameMode)
        assertEquals(5, player.inventory.getItem(0)?.amount)
        assertEquals(before, Files.readString(file))
    }

    private fun world(name: String) = ProfileScope.of(ContainerType.WORLD, name, owner)

    private fun savedHealth(scope: ProfileScope): Double? =
        data.findPlayerProfile(scope.forProfileType(ProfileTypes.SURVIVAL)).join().orElseThrow().get(Sharables.HEALTH)

    private fun writeHealth(scope: ProfileScope, health: Double, creative: Boolean = false) {
        val key = scope.forProfileType(if (creative) ProfileTypes.CREATIVE else ProfileTypes.SURVIVAL)
        val profile = PlayerProfile.newProfile(key)
        profile.set(Sharables.HEALTH, health)
        data.updatePlayerProfile(profile).join()
    }

    private fun path(relative: String): Path = multiverseInventories.dataFolder.toPath().resolve(relative)

    private fun fixture(relative: String, contents: String): Path {
        val file = path(relative)
        Files.createDirectories(file.parent)
        return Files.writeString(file, contents)
    }
}
