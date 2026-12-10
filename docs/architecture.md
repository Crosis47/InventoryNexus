# InventoryNexus architecture

`MultiverseInventories` is InventoryNexus's standalone Bukkit bootstrap. It uses its own `PluginServiceLocator`, command manager and Bukkit listeners. Multiverse-Core is optional and can register the `ll:` destination and coordinate destination world game modes. `MultiverseIntegration` adapts those Core features to the same ownership, transition and storage services used in standalone mode.

JSON is the default storage backend. JSON and MariaDB confirm local recovery of outgoing changes before a profile switch. Background publication can still be pending after acceptance. Storage and Multiverse integration changes take effect on a full restart. See the [storage and recovery guide](migration.md#storage-and-recovery).

## Profile ownership and recovery

`ProfileOwnership` resolves each managed share to a world or group and a profile type. `InventoryDataProvider` uses those canonical owners for views, edits and grants. An edit to the player's active owner uses the live inventory. Stored edits validate the owner and original slots before saving and can mark affected carried slots for reload at login. `GiveCommand` uses the same path and reports the quantity that actually fit, including partial and zero acceptance.

`YamlWorldGroupManager` parses and validates a candidate before publishing it. Invalid configuration and policy changes that would move a connected player's managed inventory to another owner are rejected. Pending quit saves also protect the old owner until custody is settled.

`ShareHandler` checks the transition event veto, loads the incoming profiles and confirms a recoverable outgoing checkpoint before applying the destination. `ShareHandleListener` advances the active owner only after a successful transition or a confirmed unchanged route. A failed mode change is cancelled. A failed world handoff disconnects the player. A veto retains the previous owner for later reconciliation or quit, preserving attribution of the carried inventory. Quit writes are tracked before a later login or ownership change can proceed.

World or group ownership is resolved before mode policy. Shared sharables use the owning scope's `SURVIVAL` profile, preserving the existing value when mode separation is enabled. A group override governs its group-owned shares, including an explicit empty override. World-owned and mirrored per-world shares use the global rules. Disabled or unavailable optional shares remain disabled, while isolated mode entries stay in storage.

On a mode-only transition, `AffectedProfiles` excludes common sharables from both capture and application. Location reads and writes, death resets and normal world transitions use the same mode policy. The world transition listener uses the outgoing world's mode and the applied destination mode. With `integrations.multiverse.coordinate-world-gamemode: true`, the adapter invokes Core's `EnforcementHandler` before reading the destination inventory. Core's own configuration and bypass permissions still decide whether enforcement applies. This invokes its game-mode check earlier than its configured delay and leaves its scheduled flight behavior in place. The helper is a Core service rather than a standalone API contract. It was checked with Core 5.8.2. Set `coordinate-world-gamemode: false` to keep Core's timing and handle a later mode change as a separate transition.

## Storage contract

`ProfileDataSource` is the public profile service. `ProfileKey` identifies one profile by player UUID, world or group, and profile type. `ProfileScope` identifies all profile types for the same player and world or group. The player name is metadata. The JSON provider uses the player name index to keep reading and writing the existing scoped filenames. Existing callers of the file-key clone and delete methods can use the deprecated adapters during migration to the scoped methods.

`CachedProfileDataSource` coordinates the logical caches and delegates persistence to `ProfileStorage`. `FlatFileProfileStorage` owns file paths, JSON encoding, the raw document cache and legacy filename migration. `GlobalProfile` holds typed metadata in memory, separate from its stored representation. The public service can return a working profile for an absent record or explicitly check storage for presence. Stored read and decoding failures are reported separately. Share handling loads all incoming profiles before applying values, and a failed destination load stops the mode change or ends the world-change session.

The JSON provider queues operations for every file they touch and replaces a written document with an atomic same-directory move. Profile writes detach mutable built-in inventory and location data. A targeted write retains unrecognized shares and other modes in the JSON document. Whole-scope clones retain unrecognized mode records. Name moves preflight conflicts across scopes. Each file moves separately, so an interrupted multi-file name migration can require a retry.

JSON remains the default. World and mode transitions checkpoint outgoing edits to a bounded local journal before applying the destination inventory. JSON keeps accepted snapshots readable while workers publish the profile files in order and retry failures with backoff. Startup replays the `json-journal` directory before binding the JSON backend for gameplay or exporting it to MariaDB. If startup fails for an existing profile installation, the plugin closes player admission until storage starts successfully. Keep the journal with the other plugin data and replay any pending entries before downgrading to a release without JSON journaling.

**Historical validation recorded by 2026-12-08.** Ten contract tests covered missing records, corrupted files and encodings, name and UUID resolution, queued writes, scoped edits, detached items and legacy metadata. On disposable Paper 26.3 build 227, the plugin loaded copied Survival and Creative inventories and a last location, updated a copied Multiverse-Inventories profile, and read back the update and all three items after a restart. The two source profile checksums matched after the run. A simulated Java client also exercised mode and world transitions, `/inventorynexus lastlocation`, and inventory restoration after reconnecting after a server restart.

## MariaDB provider

`MariaDbProfileStorage` implements the same storage contract as JSON. Its profile primary key combines player UUID, world or group scope, scope name and profile type. It stores one versioned profile payload per row using the existing sharable codecs, including Paper inventory bytes. Global metadata and the player name index occupy separate tables. Profile types and sharable fields the current plugin does not recognize can survive scope clones and supported payload updates.

Explicit initialization creates the first InnoDB schema under a database advisory lock. An interrupted initialization leaves version `0` and can be retried explicitly. Ordinary opens verify the version and table engines. Writes, clones, deletes and read-modify-write operations use transactions. After a failed or ambiguous commit the caller receives an error and can read the authoritative state before retrying an edit.

A bounded queue includes both running and waiting work. Operations on the same UUID run in submission order. A clone reserves both UUIDs, and index replacement and enumeration run after earlier queued operations. HikariCP provides the pool. Connection acquisition, driver connection and socket work, and statements have separate limits. Diagnostics expose the schema version, pool counts and queue depth. Only one InventoryNexus instance should own a set of tables. [HikariCP configuration](https://github.com/brettwooldridge/HikariCP#configuration-knobs-baby)

MariaDB uses one advisory writer lease per database and prefix. At startup it verifies the installation identity, replays the pending journal, and loads profile records into memory. Player admission checks the lease from the async pre-login thread. Workers commit journal entries in order and retry transient failures. An unrecoverable error such as a lost lease pauses future transitions and retains the pending edits for startup replay. Gameplay does no JDBC work on the server thread.

The staging path keeps the profile working set in memory and uses one MariaDB instance per database and table prefix. Production-sized memory and throughput validation remains open.

### MariaDB integration tests

#### Warm-state and name-index measurements recorded by 2026-12-08

Use a disposable MariaDB database with the integration-test environment variables below. Set `INVENTORYNEXUS_MEASURE_STORAGE=1` and run `gradlew test --tests "*MariaDbWarmStateMeasurementTest"`. The fixed-seed corpus creates six profiles per player with approximately 1–5 KiB of encoded payload per profile, plus global rows and names. It models payload sizes using synthetic bytes. Startup covers journal replay, the warm-state reads and name-index loading after the pool and writer lease open. Retained heap is a post-GC JVM delta. Rename latency is the median of seven writes through journal removal, with a 1 ms polling interval. SQL triggers count affected rows, and a separate held table lock lets the fixture measure the journal entry before removal.

Measured on Windows with JDK 21 and disposable loopback MariaDB 11.4.14. Each cell lists the baseline and the per-name implementation.

| Players / profiles | Warm startup | Post-GC heap delta | Journal bytes per rename | Profile-name rows changed | Median rename publication |
| --- | ---: | ---: | ---: | ---: | ---: |
| 500 / 3,000 | 19.9 → 12.6 ms | 10.06 → 10.11 MiB | 28,018 → 74 | 1,000 → 1 | 18.15 → 7.97 ms |
| 5,000 / 30,000 | 184.7 → 186.3 ms | 91.48 → 91.88 MiB | 280,018 → 74 | 10,000 → 1 | 112.23 → 9.28 ms |

The second heap delta replaces the retained state from the first run. Adding the deltas puts the 30,000-profile working set at roughly 102 MiB in this fixture, separate from Paper and other plugins. Treat 30,000 profiles at this payload size as the measured staging envelope. Startup peak heap and production-load capacity remain unmeasured. The baseline ran in isolation and the updated measurement ran with the full test suite. Treat the instrumented latency samples as estimates and the byte and row counts as direct measurements.

Rebuild and import still replace the entire index. Ordinary observations journal the affected UUIDs. Existing version 1 and 2 entries replay as before. Version 3 marks name updates, so drain pending entries with the current build before downgrading.

Run `gradlew test` with `INVENTORYNEXUS_TEST_MARIADB_PORT`, `INVENTORYNEXUS_TEST_MARIADB_DATABASE`, `INVENTORYNEXUS_TEST_MARIADB_USERNAME`, and `INVENTORYNEXUS_TEST_MARIADB_PASSWORD` set for a disposable MariaDB instance bound to loopback. The tests create their own table prefixes plus a test trigger. They cover schema startup, persistent items and locations, transaction rollback, corrupt payloads, and recovery after a timed-out statement. Use a clean database dedicated to the tests.

**Historical validation recorded by 2026-12-08.** The staging build passed 62 tests, including seven against MariaDB 11.4.14. Disposable Paper 26.3 build 227 exercised both fresh initialization and JSON import from the generated config. A simulated Java client confirmed world and game-mode changes, last-location restoration, inventory persistence after restart, and login denial while the database was unavailable. The copied JSON files matched their pre-import checksums. A provider-level probe also verified nested shulker items and persistent data through a restart of both services.

## Active inventory checkpoints

The checkpoint service uses Paper's native player save, which records the active inventory and a marker for the world and mode that own it in the same player-data file. The scheduler compares carried inventory and ender chest contents to the previous checkpoint, performs at most two scheduled checks each tick, and postpones saves while the player is dead or carrying an item on the cursor. Successful transitions checkpoint the outgoing inventory when it changed and queue the settled destination for a save. Explicit profile loads on join still apply administrative edits. Otherwise, the native ownership marker takes precedence over potentially stale last-world metadata during recovery. [Paper player-data save API](https://jd.papermc.io/paper/1.21.10/org/bukkit/entity/Player.html#saveData())

**Historical validation recorded by 2026-12-08.** The build passed 65 tests. In separate disposable Paper 26.3 runs with JSON and MariaDB, a simulated player changed their inventory, armor, offhand, and ender chest. The server was force-stopped after a periodic save while the player was still connected. Both runs recovered all four changes on reconnect and left the stale world profile untouched.

## MariaDB inventory history

History is opt-in and uses three versioned tables separate from current inventories. Each snapshot records a player UUID, the world and mode of the carried inventory, the canonical profile owners of its inventory fields, and its trigger. An auto-increment ID orders snapshots captured in the same millisecond. The payload uses Paper's versioned item bytes and preserves inventory, armor, offhand, ender chest, and cursor contents for managed shares. Identical payloads share a SHA-256 content key across events and players. [Paper item serialization API](https://jd.papermc.io/paper/1.21.10/org/bukkit/inventory/ItemStack.html#serializeItemsAsBytes(org.bukkit.inventory.ItemStack%5B%5D))

History captures read live data on the server thread. Periodic checks run at most twice per tick. Ordinary captures skip Spectator mode, and transition captures skip a Spectator source. Captures compare the inventory with the last accepted snapshot for the same ownership layout. The MariaDB check also suppresses unchanged captures after reconnect or restart. Lists hide repeats from older versions before applying pagination and preserve direct ID lookups. History JDBC work has a separate bounded queue and shares the MariaDB connection pool. Accepted captures drain on clean shutdown. The active profile journal and native crash checkpoints handle current state.

The default 48-hour retention prunes snapshots and unreferenced payloads in bounded transactions. It keeps the newest snapshot at or before the cutoff for each player and ownership layout. Read-only commands expose status, recent snapshot pages, manual capture, and saved item slots.

Timestamp inspection uses the existing player/time index. It selects only rows at or before the requested time and breaks millisecond ties by descending snapshot ID. ID and time lookups verify the payload hash. Captures and live comparisons use the carried profile, which can remain at the source after a veto. Transition captures use their explicit outgoing context. Sections without a unique, established read route are omitted, including sections that a bypass leaves unverified. The cursor follows the inventory contents route. A later handoff that loads a section from its expected owner makes that section eligible again. Comparisons require matching captured layouts and compare full item identity and quantity so slot moves or stack splits alone do not count as item gains or losses.

Existing snapshots remain readable with their recorded labels and layouts. Earlier releases could save source items under destination labels after a veto. Those stored rows lack enough information to identify or safely relabel them. Verify the provenance of a suspect older snapshot independently before restoring it.

Confirmed restores require the same online player and owners for the captured carried sections. A fresh pre-restore snapshot is committed even when its payload matches the latest snapshot. InventoryNexus rechecks the target session, ownership, carried items and viewer permissions after the backup commits. It then uses the live editor's replacement and rollback path.

**Historical validation recorded by 2026-12-08.** All 68 tests passed, including MariaDB checks for deduplication, stable ordering, bounded cleanup, and retention anchors. A disposable Paper 26.3 server enabled history on an initialized unprefixed MariaDB database. A simulated Java client verified periodic deduplication through location changes, outgoing world and mode snapshots, and pre-death inventory capture. Manual capture and lookup worked in the console. After restart, lookup still returned the death snapshot, and Paper reconstructed nested shulker contents and persistent item data from the periodic payload.

## Imported baseline at d7a4649a (2026-09-27)

The imported Multiverse-Inventories tree is at `d7a4649a`. Its Gradle 8.10.2 wrapper and Multiverse convention plugin 1.2.2 target Paper API 1.21.10, use Kotlin/JUnit and MockBukkit 4.98.0, and compile against Multiverse-Core 5.3.0. Paper 26.3 requires Java 25 or newer at runtime. Retain the older API build floor where the existing behavior depends only on supported APIs, and verify the resulting artifact separately on Paper 26.3.

The default Java 26 launcher failed before compilation because Gradle 8.10.2 cannot read class-file version 70. With Java 21, the original `test build` reached a Javadoc output-directory error. Running `test shadowJar --continue` separately produced the original JAR and recorded 35 tests with 10 failures. The first failure was invalid JSON during concurrent profile operations, followed by nine fixture teardown failures. InventoryNexus uses a per-file future chain for ordered file operations, including operations touching two files, and a Core-free fixture that always resets MockBukkit.

### Baseline repository map

| Area | Implementation at baseline |
| --- | --- |
| Bootstrap and API | `MultiverseInventories`, `MultiverseInventoriesPluginBinder`, and `MultiverseInventoriesApi`. Core supplies the parent HK2 locator, listeners, command manager, locale registry, and destination registry. The API exposes managers, storage, and share helpers. Third parties can also subscribe to events under `event` and register sharables. |
| Persistent profiles | `ProfileDataSource` defines access and edits. `FlatFileProfileDataSource` stores world/group profiles in player-named JSON files, with mode entries selected by `ProfileTypes`. `ProfileKey` carries scope, profile type and player identity. `ProfileFileKey` and `ProfileFilesLocator` describe whole-file operations. `PlayerProfile` is in `profile/data`, separate from `GlobalProfile` in `profile`. |
| Global data and identity | `GlobalProfile` stores last world, last known name, and the load-on-login flag. Global files are UUID keyed. `PlayerNamesMapper` indexes names and UUIDs and participates in legacy name migration. Ordinary world/group files still depend on the stored player name. |
| Caches and ordering | `ProfileCacheManager` uses Caffeine for files, profiles and globals. `ProfileContainerStoreProvider` provides scope containers. `AsyncFileIO` uses a worker pool and per-file latches. It does not establish a single per-player transaction across scopes. `FutureNow` can wait for data on the calling thread. A database provider cannot inherit these scheduling guarantees unchanged. |
| Transitions | `ShareHandleListener` handles join, quit, world and mode changes, teleport, portals, death, respawn and unload. `GameModeShareHandler`, `WorldChangeShareHandler`, `ReadOnlyShareHandler` and `WriteOnlyShareHandler` build `AffectedProfiles`; `ShareHandler` captures live values, applies incoming values and persists outgoing values. `ShareHandlingUpdater` applies each sharable and tracks the transition for ancillary listeners. |
| World sharing | `YamlWorldGroupManager` loads `groups.yml`; `AbstractWorldGroupManager` indexes membership and reports overlaps; `WorldGroup` resolves enabled and disabled sharables. World groups can overlap for distinct shares. The existing default-group, optional-share and bypass rules govern the world dimension of ownership. |
| Last location | `SingleShareWriter` records configured optional state on departure, mode switch, quit and shutdown. `SingleShareReader` serves single-value reads. `Sharables.LAST_LOCATION` applies saved locations, and `LastLocationDestination`/`LastLocationDestinationInstance` adapt them to Core's `ll:` destination. Death clears location through `ShareHandleListener`; `RespawnListener` handles configured group spawns. |
| Serialization | `PlayerProfileJsonSerializer` translates profiles through registered `SharableSerializer`s. `InventorySerializer`, `ItemStackConverter`, and `LocationSerializer` retain legacy forms and Paper's byte serialization path. `Sharables` registers standard, optional, composite and custom entries; `Shares` resolves aliases and exclusions. Keep the JSON keys, serializable aliases and Paper item byte path stable. |
| Migration and compatibility | Config nodes use versioned migrations. Profile code reads legacy formats and migrates name changes. `dataimport`, `profile/nbt`, and `profile/bulkedit` support legacy imports and maintenance. Optional integrations include LuckPerms, PlaceholderAPI, DiscordSRV and economy through Core. |
| Verification | Baseline tests cover config migration, group resolution, profile I/O, rename, mode/world transitions, locale and commands. The fixture always loads Core. Upstream CI delegates testing, artifact comments and release publishing to Multiverse workflows. Standalone tests must run with Core absent, including on real Paper. |

### Original Multiverse dependency audit

`rg '^import (org\.mvplugins\.multiverse\.core|org\.mvplugins\.multiverse\.external)' src` inventories direct source references. Core 5.3.0's build lists the original coordinates for its relocated classes. Bootstrap, tests and generated HK2 descriptors also impose dependencies beyond Java imports.

| Dependency surface | Standalone replacement |
| --- | --- |
| `module`, `inject`, HK2 contracts, Jakarta annotations and providers | Own `JavaPlugin` lifecycle and HK2 service locator. Load only this plugin's generated descriptors and explicitly bind Bukkit services. Independently package HK2 and Jakarta libraries. |
| `command`, flags, queue, ACF, argument resolution and completions | Package ACF independently and retain the command implementations, parsing, authorization and confirmation behavior. Resolve worlds and permissions from Bukkit. Give `/inventorynexus` its own command manager and confirmations. |
| `config.handle`, `config.migration`, `config.node`, CommentedConfiguration | Retain the small BSD-licensed node, serializer, handle and migration components in InventoryNexus, independently package CommentedConfiguration, and retain the legacy formats. |
| `locale`, `locale.message`, ACF locale classes and chat formatting | Independently load InventoryNexus bundles through ACF, retain message substitution and required shared translations. |
| `world`, `world.location`, `WorldManager`, `LoadedMultiverseWorld`, `MultiverseWorld` | Use Bukkit for loaded world discovery and spawn positions. Retain named unloaded locations as serializable data. Permit unloaded names in group configuration. Multiverse aliases and configured world metadata belong in the adapter. |
| `dynamiclistener`, Core reload/debug events and world load/unload events | Own Bukkit listener registration and lifecycle. Keep feature-detected Paper event hooks. Core reload/debug interaction, where provided, belongs in the adapter. |
| `destination`, `AsyncSafetyTeleporter`, Core scheduling | Keep one native last-location resolver. Use Paper async chunk loading and teleportation with Bukkit fallback where supported. The Core adapter registers `ll:` and delegates resolution to the same service. |
| `economy.MVEconomist` | Use Vault's registered economy provider when available, so the optional economy sharable can run independently of Core. |
| `utils`, `exceptions`, `Attempt`, `FailureReason`, permission helpers | Retain needed license-compatible utilities or replace usage with standard Java and Bukkit. |
| Core-relocated Vavr, JetBrains annotations and bStats | Independently declare Vavr and annotations. Omit the upstream metrics ID and updater. |
| Core-provided transitive dependencies and Core test fixture | Declare runtime libraries explicitly, keep optional plugin APIs compile-only, and move most tests to a Core-free fixture. Keep separate adapter verification. Inspect the JAR for dependency and descriptor coverage. |

## Early standalone validation recorded by 2026-12-08

| Check | Result |
| --- | --- |
| Gradle/JUnit | The Java 21 build passed 42 tests with no skips, errors or failures. Coverage includes concurrent file operations, all four game modes, per-group overrides, an empty override, optional shares, shared-location reset on death and cancellation. |
| Standalone Paper 26.3 build 227 | The plugin started without Multiverse. A local protocol test player exercised exact position retention in Survival and Creative, item separation, restart persistence, an ungrouped hub, Nether and End world teleports, and the native last-location command. |
| Paper with Multiverse | Core 5.8.2, Portals 5.3.0 and NetherPortals 5.1.0 started with InventoryNexus. The same profile checks passed, plus `/mvtp ll:world` and a single inventory transition into a world with an enforced Creative mode despite Core's five-tick enforcement delay. Portal travel itself was outside this run. |
| Optional integration failure | Absent Core, a disable-on-enable test stub, an unsupported Core API stub and explicitly disabled integration all allowed InventoryNexus startup. With Multiverse-Inventories 5.3.6 installed, InventoryNexus rejected the simultaneous installation. |
| Copied-data cutover | A disposable Multiverse-Inventories 5.3.6 server generated a test profile. InventoryNexus read its copied JSON and vanilla player data, then restored the inventory after leaving and re-entering the original group. The preserved input profile matched the source checksum. |

The tests used disposable local servers and a simulated Java client. Bedrock gameplay, production-sized migration and load testing, portal travel and broader third-party API compatibility remain staging checks.
