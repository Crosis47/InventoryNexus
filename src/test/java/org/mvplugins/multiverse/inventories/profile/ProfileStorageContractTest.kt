package org.mvplugins.multiverse.inventories.profile

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.inventory.ItemStack
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.mvplugins.multiverse.inventories.TestWithMockBukkit
import org.mvplugins.multiverse.inventories.config.InventoriesConfig
import org.mvplugins.multiverse.inventories.event.GameModeChangeShareHandlingEvent
import org.mvplugins.multiverse.inventories.handleshare.ProfileOwnership
import org.mvplugins.multiverse.inventories.handleshare.ReadOnlyShareHandler
import org.mvplugins.multiverse.inventories.handleshare.SavedInventoryOwners
import org.mvplugins.multiverse.inventories.handleshare.ShareTransitionOutcome
import org.mvplugins.multiverse.inventories.internal.world.location.UnloadedWorldLocation
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile
import org.mvplugins.multiverse.inventories.profile.key.ContainerType
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey
import org.mvplugins.multiverse.inventories.profile.key.ProfileScope
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes
import org.mvplugins.multiverse.inventories.share.Sharables
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfileStorageContractTest : TestWithMockBukkit() {

    private lateinit var data: ProfileDataSource
    private lateinit var cache: ProfileCacheManager
    private val owner = GlobalProfileKey.of(UUID.randomUUID(), "StorageTest")

    @Test
    fun `JSON discovery keeps scope identity and raw types while the current view filters applicable modes`() {
        val world = world("archive")
        val group = ProfileScope.of(ContainerType.GROUP, "archive", owner)
        fixture("worlds/archive/StorageTest.json", """{"CREATIVE":{"stats":{"hp":"12.0"}},"LEGACY":{"extra":"kept"}}""")
        fixture("groups/archive/StorageTest.json", """{"SURVIVAL":{"stats":{"hp":"9.0"}},"SPECTATOR":{"extra":"kept"}}""")
        fixture("worlds/other/AnotherPlayer.json", """{"SURVIVAL":{"stats":{"hp":"3.0"}}}""")
        val expected = mapOf(world to listOf("CREATIVE", "LEGACY"), group to listOf("SPECTATOR", "SURVIVAL"))
        assertEquals(expected, data.listStoredProfiles(owner).join())
        assertTrue(data.listStoredProfiles(GlobalProfileKey.of(UUID.randomUUID(), "Absent")).join().isEmpty())

        val config = serviceLocator.getService(InventoriesConfig::class.java)
        val view = serviceLocator.getService(InventoryDataProvider::class.java)
        config.enableGamemodeShareHandling = true
        assertEquals(setOf(world.forProfileType(ProfileTypes.CREATIVE), group.forProfileType(ProfileTypes.SURVIVAL),
            group.forProfileType(ProfileTypes.SPECTATOR)), view.listProfiles(owner).join().toSet())
        config.enableGamemodeShareHandling = false
        assertEquals(listOf(group.forProfileType(ProfileTypes.SURVIVAL)), view.listProfiles(owner).join())
    }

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
    fun `JSON inventory conflicts make no writes and a journal replays the edit with its scoped reload`() {
        val world = world("editor-json").forProfileType(ProfileTypes.SURVIVAL)
        val group = ProfileScope.of(ContainerType.GROUP, "editor-group", owner).forProfileType(ProfileTypes.SURVIVAL)
        val item = ItemStack.of(Material.DIAMOND, 5)
        val before = arrayOfNulls<ItemStack>(36).also { it[0] = item }
        val patch = listOf(InventoryProfileChange(world, Sharables.INVENTORY, before, arrayOfNulls(36)),
            InventoryProfileChange(group, Sharables.OFF_HAND, arrayOfNulls(1), arrayOf(item)))
        data.updatePlayerProfile(PlayerProfile.newProfile(world).apply {
            set(Sharables.INVENTORY, before)
            set(Sharables.HEALTH, 9.0)
        }).join()
        data.updatePlayerProfile(PlayerProfile.newProfile(group).apply {
            set(Sharables.OFF_HAND, ItemStack.of(Material.SHIELD))
        }).join()
        assertFailsWith<CompletionException> { data.modifyGlobalProfile(owner, { it.addInventoryReloads(patch) }, patch).join() }
        assertTrue(data.getExistingGlobalProfile(owner).join().isEmpty)
        assertEquals(5, data.findPlayerProfile(world).join().orElseThrow().get(Sharables.INVENTORY)[0].amount)
        assertEquals(Material.SHIELD, data.findPlayerProfile(group).join().orElseThrow().get(Sharables.OFF_HAND).type)
        data.deletePlayerProfile(group).join()

        // Replay one entry with both profiles and the login metadata.
        val journal = DatabaseJournal(path("json-journal"))
        val global = GlobalProfile(owner.playerUUID, owner.playerName, "editor-json", false).apply { addInventoryReloads(patch) }
        val worldRow = InventoryProfileChange.edit(world, listOf(patch[0]), PlayerProfileJsonSerializer.serialize(
            data.findPlayerProfile(world).join().orElseThrow(), emptyMap()))
        val groupRow = InventoryProfileChange.edit(group, listOf(patch[1]), emptyMap())
        journal.append(DatabaseState.Edit(listOf(worldRow, groupRow),
            listOf(DatabaseState.GlobalEdit(owner.playerUUID, global.snapshot())), mapOf(owner.playerUUID to owner.playerName)))
        serviceLocator.getService(FlatFileProfileStorage::class.java).openJournal(path("json-journal"), multiverseInventories.logger)
        assertTrue(journal.entries().isEmpty())
        assertEquals(9.0, data.findPlayerProfile(world).join().orElseThrow().get(Sharables.HEALTH))
        assertTrue(data.findPlayerProfile(world).join().orElseThrow().get(Sharables.INVENTORY).none { it != null && !it.isEmpty })
        assertEquals(item, data.findPlayerProfile(group).join().orElseThrow().get(Sharables.OFF_HAND))
        assertEquals(global.inventoryReloads(), data.getExistingGlobalProfile(owner).join().get().inventoryReloads())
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
    fun `offline replay preserves unrelated native slots and refuses a partly matching source`() {
        val target = server.addPlayer("ReplaySlots")
        val global = GlobalProfileKey.of(target)
        val policy = serviceLocator.getService(ProfileOwnership::class.java).policy()
        val owners = SavedInventoryOwners.capture(policy, target, target.world.name, target.gameMode)
        val owner = owners.readOwner(Sharables.INVENTORY)
        val diamond = ItemStack.of(Material.DIAMOND, 5)
        fun inventory(slot: Int) = arrayOfNulls<ItemStack>(36).also { it[slot] = diamond }
        data.updatePlayerProfile(PlayerProfile.newProfile(owner).apply {
            set(Sharables.INVENTORY, inventory(0))
        }).join()
        for (slot in 0..1) {
            val patch = listOf(InventoryProfileChange(owner, Sharables.INVENTORY, inventory(slot), inventory(slot + 1)))
            data.modifyGlobalProfile(global, { it.addInventoryReloads(patch) }, patch).join()
        }
        val pending = data.getExistingGlobalProfile(global).join().get().inventoryReloadSlots()
        target.inventory.setItem(0, diamond.clone())
        target.inventory.setItem(8, ItemStack.of(Material.GOLD_INGOT, 3))
        repeat(2) {
            assertEquals(ShareTransitionOutcome.APPLIED,
                ReadOnlyShareHandler.reloadEditedInventory(multiverseInventories, target, owners, pending))
            assertTrue(target.inventory.getItem(0)?.isEmpty != false)
            assertTrue(target.inventory.getItem(1)?.isEmpty != false)
            assertEquals(5, target.inventory.getItem(2)?.amount)
            assertEquals(3, target.inventory.getItem(8)?.amount)
        }

        target.inventory.setItem(0, diamond.clone())
        assertFailsWith<RuntimeException> {
            ReadOnlyShareHandler.reloadEditedInventory(multiverseInventories, target, owners, pending)
        }
        assertEquals(5, target.inventory.getItem(0)?.amount)
        assertEquals(5, target.inventory.getItem(2)?.amount)
        assertEquals(3, target.inventory.getItem(8)?.amount)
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
    fun `concurrent legacy reads keep each player's location and potion effects`() {
        val legacyWorld = server.addSimpleWorld("legacy-shares")
        fixture("worlds/legacy-shares/StorageTest.json", """
            {"SURVIVAL":{"lastLocation":"{\"wo\":\"legacy-shares\",\"x\":12.5,\"y\":64,\"z\":-3,\"ya\":90,\"pi\":15} ",
                         "potions":"[{\"pt\":1,\"pd\":200,\"pa\":0}] "}}
        """.trimIndent())
        fixture("worlds/legacy-shares/OtherLegacy.json", """
            {"SURVIVAL":{"lastLocation":"{\"wo\":\"legacy-shares\",\"x\":-25,\"y\":72,\"z\":41.5,\"ya\":-45,\"pi\":-10}",
                         "potions":"[{\"pt\":5,\"pd\":360,\"pa\":2}]"}}
        """.trimIndent())
        val firstKey = world(legacyWorld.name).forProfileType(ProfileTypes.SURVIVAL)
        val secondKey = ProfileScope.of(ContainerType.WORLD, legacyWorld.name,
            GlobalProfileKey.of(UUID.randomUUID(), "OtherLegacy")).forProfileType(ProfileTypes.SURVIVAL)
        val firstLocation = Location(legacyWorld, 12.5, 64.0, -3.0, 90f, 15f)
        val secondLocation = Location(legacyWorld, -25.0, 72.0, 41.5, -45f, -10f)
        val firstEffects = arrayOf(PotionEffect(PotionEffectType.SPEED, 200, 0))
        val secondEffects = arrayOf(PotionEffect(PotionEffectType.STRENGTH, 360, 2))
        val storage = serviceLocator.getService(FlatFileProfileStorage::class.java)

        repeat(256) {
            val firstRead = storage.readProfile(firstKey)
            val secondRead = storage.readProfile(secondKey)
            val first = firstRead.get(5, TimeUnit.SECONDS).orElseThrow()
            val second = secondRead.get(5, TimeUnit.SECONDS).orElseThrow()
            assertEquals(firstLocation, first.get(Sharables.LAST_LOCATION))
            assertContentEquals(firstEffects, first.get(Sharables.POTIONS))
            assertEquals(secondLocation, second.get(Sharables.LAST_LOCATION))
            assertContentEquals(secondEffects, second.get(Sharables.POTIONS))
        }
    }

    @Test
    fun `legacy share fallbacks and modern serialization remain compatible`() {
        val fixtureWorld = server.addSimpleWorld("share-formats")
        val scope = world(fixtureWorld.name)
        val key = scope.forProfileType(ProfileTypes.SURVIVAL)
        val storage = serviceLocator.getService(FlatFileProfileStorage::class.java)
        val file = fixture("worlds/share-formats/StorageTest.json", """
            {"SURVIVAL":{"lastLocation":{"wo":"share-formats","x":5,"y":65,"z":-8},
                         "potions":"[{\"pt\":1,\"pd\":200,\"pa\":0}]"},
             "CREATIVE":{"lastLocation":"{","potions":"{}","stats":{"hp":"9.0"}}}
        """.trimIndent())
        val before = Files.readString(file)
        val malformed = storage.readProfile(scope.forProfileType(ProfileTypes.CREATIVE))
            .get(5, TimeUnit.SECONDS).orElseThrow()
        assertNull(malformed.get(Sharables.LAST_LOCATION))
        assertContentEquals(emptyArray<PotionEffect>(), malformed.get(Sharables.POTIONS))
        assertEquals(9.0, malformed.get(Sharables.HEALTH))
        assertEquals(before, Files.readString(file))

        val location = Location(fixtureWorld, 5.0, 65.0, -8.0)
        val effects = arrayOf(PotionEffect(PotionEffectType.SPEED, 200, 0))
        val legacy = storage.readProfile(key).get(5, TimeUnit.SECONDS).orElseThrow()
        assertEquals(location, legacy.get(Sharables.LAST_LOCATION))
        assertContentEquals(effects, legacy.get(Sharables.POTIONS))

        val serialized = PlayerProfileJsonSerializer.serialize(legacy, emptyMap())
        val modern = PlayerProfileJsonSerializer.decodeRecord(PlayerProfileJsonSerializer.encodeRecord(serialized))
        assertEquals(location, assertIs<UnloadedWorldLocation>(modern["lastLocation"]).toBukkitLocation())
        assertEquals(effects.toList(), assertIs<List<*>>(modern["potions"]))
        val restored = PlayerProfileJsonSerializer.deserialize(key, modern)
        assertEquals(location, assertIs<UnloadedWorldLocation>(restored.get(Sharables.LAST_LOCATION)).toBukkitLocation())
        assertContentEquals(effects, restored.get(Sharables.POTIONS))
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
