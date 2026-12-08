# InventoryNexus Codebase Review and Implementation Plan

Reviewed 2026-12-08 at commit `a76b667461f2176197b1fd99e2639f201f94b2ee`. This revision updates the existing repository review against the committed history browser and replaces its malformed implementation section. Source paths beginning with `commands/`, `profile/`, `history/`, `internal/`, `listeners/`, `view/` or `handleshare/` are relative to `src/main/java/org/mvplugins/multiverse/inventories/`. Kotlin tests use the same package root under `src/test/java/`.

## 1. Executive Summary

InventoryNexus has a solid standalone bootstrap, an optional Multiverse adapter, explicit storage contracts, Paper item codecs, and tests for both JSON and MariaDB. The highest-priority risks arise when live inventories change hands during world and mode transitions, administrative editing and changes to group ownership. Fixing source-save acceptance and owner tracking first gives those workflows one reliable persistence contract. Retain atomic JSON replacement, MariaDB journaling and the existing history retention anchors, and use production-shaped measurements to decide whether database scaling work merits code changes.

### Review evidence and limits

- The current checkout rebuilt with `gradlew.bat build --offline --no-daemon --rerun-tasks` on Temurin 21.0.12.1. All eight tasks ran, 67 tests passed, and 12 database tests skipped because MariaDB was unset. The shaded JAR contained plugin metadata, HK2 descriptors, HistoryMenu, locale bundles and notices. The root group example was absent from the JAR.
- The SQL-enabled build used the existing fixture runner and a fresh disposable loopback MariaDB 11.4.14 database. All 79 tests passed with zero failures or skips. Event-order, failure-handling and scaling findings below describe source behavior unless identified as runtime measurements.
- Coverage included plugin lifecycle, HK2/ACF discovery, config and group migration, world/game-mode transitions, share ownership and codecs, JSON and SQL storage and schemas, journal and local checkpoints, history and admin GUIs, permissions, bulk actions and importer hooks, optional integrations, metadata, locales, build/CI and existing tests and fixtures. Generated source, Gradle caches and vendored code were excluded from detailed review. A tracked generated diagnostic was identified from the Git inventory.
- Security checks followed command permissions, async responses, SQL binding, configuration and JDBC setup. Profile data queries bind values and interpolate validated table prefixes or internal query fragments. TLS verification defaults to enabled, the driver download is SHA-256 checked, and the configured password is excluded from the generic command property list and settings string. The [OSV batch query API](https://google.github.io/osv.dev/api/#tag/api/operation/OSV_QueryBatch) returned no matches for the exact Connector/J 4.0.0, HikariCP 6.3.3 and json-smart 2.6.0 Maven coordinates. Full transitive advisory coverage and external provider compatibility remain unverified.
- No new live Paper, Bedrock, crash injection, heap sizing or production-load checks were run. The relevant runtime checks are in §8. Performance findings P2-01 and P2-02 are measured investigations with conditional changes. Compatibility removal in §4 remains gated where external usage is plausible. Compilation warns about the inherited Bukkit Conversations APIs used by group prompts. Replacement depends on a supported target that requires it.

## 2. Prioritized Action Items

| Priority | Meaning |
|---|---|
| P0 | Critical data loss, security breach, severe corruption or production crash. |
| P1 | Realistic reliability, behavior, security or usability degradation. |
| P2 | Structural debt, release coverage gaps or evidence-led performance work. |
| P3 | Low-risk polish, cleanup or developer experience. |

### P0

#### P0-01 · Transitions can replace live data before the outgoing inventory is secured

- **Affected files and symbols** handleshare/ShareHandler.java `handleSharing`, `updateProfiles`; listeners/ShareHandleListener.java `playerTeleport`, `playerQuit`; profile/MariaDbLiveStorage.java `commit`.
- **Problem** On JSON the incoming inventory is applied before the outgoing write is scheduled and completion only logs failures. MariaDB checkpoints before applying but each outgoing owner submits its own journal entry, so capacity or append failure can leave a prefix accepted. `playerTeleport` waits on the last-location future outside its failure handler; `playerQuit` can exit before capturing the active profile if the optional location write fails.
- **Impact** Lost outgoing items or a partially recorded transition during storage trouble; an optional location error can block independent disconnect persistence.
- **Recommended fix** Make outgoing inventory acceptance explicit before updating live ownership. Group MariaDB changes into a single existing `DatabaseState.Edit`; for separate JSON files define partial-write retry and native recovery without promising cross-file atomicity. Make location failure visible and independent when safe.
- **Dependencies** None. **Related** P0-02, P1-01.
- **Regression risk** High — touches both backend boundaries and event order.
- **Validation** World and mode transfers on both stores with failing write, delayed read, multi-owner capacity, restart and disconnect. Assert durable outgoing state or preserved recovery and one authoritative owner.
- **Owner** PATCH-01 · Checkpoint A.

#### P0-02 · A cancelled share event can leave inventory ownership mislabeled

- **Affected files and symbols** handleshare/ShareHandler.java `handleSharing`; listeners/ShareHandleListener.java `playerJoin`, `playerGameModeChange`, `playerChangedWorld`; profile/PlayerInventoryCheckpoints.java `profileApplied`.
- **Problem** A veto returns the same completed future as an applied transition. Callers proceed to record the destination world or mode and reschedule native save. On join they also clear `loadOnLogin`. A veto can therefore stamp the new context onto the old inventory.
- **Impact** A later save, quit or restart can persist the old items under the wrong profile.
- **Recommended fix** Expose an explicit internal outcome for applied, unchanged and vetoed operations. Keep the public event contract, preserve source ownership on veto, and define safe handling for game-mode cancellations and post-change world events. Retain pending join load until applied.
- **Dependencies** None — co-implement with P0-01. **Related** P0-01.
- **Regression risk** High — third-party listeners and post-world-change handling.
- **Validation** Existing event fixtures with no-op, veto, normal success and load failure. On disposable Paper verify ownership and custody after save/rejoin.
- **Owner** PATCH-01 · Checkpoint A.

#### P0-03 · Closing a stale inventory editor can overwrite current items

- **Affected files and symbols** commands/InventoryModifyCommand.java `handleInventoryLoadAndDisplay`; view/ModifiableInventoryHolder.java; listeners/InventoryViewListener.java `onInventoryClose`; view/InventoryDataProvider.java `updateOnlinePlayerInventoryData`.
- **Problem** The holder keeps only target, world and profile type; close writes all slots even if untouched. Online apply checks world alone and replaces the target's entire inventory without checking the active mode, canonical owners, other editors or subsequent item changes. Menu transfers also require accounting for items already moved before a rejected save.
- **Impact** Lost newly acquired items, reinstated spent items or overwrite of a different mode in the same world.
- **Recommended fix** Bind the editor to UUID, initial items and canonical owner set. Add safe custody for GUI transfers if rejecting or retrying stale edits, and validate live context and original values before applying the permitted delta. Skip unchanged close.
- **Dependencies** PATCH-01, PATCH-03. **Related** P1-03, P1-04.
- **Regression risk** High — inventory custody and async events.
- **Validation** Verify unchanged close does zero writes, concurrent edit preserves unrelated values, world/mode changes preserve the active inventory, and item custody balances on conflict, failure and disconnect.
- **Owner** PATCH-04 · Checkpoint C.

#### P0-04 · Valid live group changes can reassign inventories already in use

- **Affected files and symbols** `MultiverseInventories.java:287` `reloadConfig`, `loadGroups`; `profile/group/YamlWorldGroupManager.java` `load`, `updateGroup`, `removeGroup`; `handleshare/WriteOnlyShareHandler.java` `prepareProfiles`.
- **Problem** Reload replaces groups and clears caches without transitioning live players under the outgoing rules. Direct membership and share edits also publish the new mapping. Quit and shutdown resolve shares against the map in force at save time. Native checkpoints track world and mode, which can stay the same when group ownership changes.
- **Impact** A valid group change can save live items into a different, already populated group or world profile and overwrite it.
- **Recommended fix** Detect effective owner changes and use the established custody contract or defer activation until affected sessions drain and save. Allow unrelated changes to go live and report maintenance requirements.
- **Dependencies** PATCH-01. **Related** P0-01, P1-06.
- **Regression risk** High — group APIs, command workflows and item ownership.
- **Validation** Use distinct populated profiles, exercise reload and direct group edits, and verify active and saved inventories through quit and restart on both stores.
- **Owner** PATCH-03 · Checkpoint E.

### P1

#### P1-01 · Existing JSON data has a fail-open startup path

- **Affected files and symbols** MultiverseInventories.java `onEnable`, `denyLoginWhileStorageIsUnavailable`; profile/StorageRuntime.java `requiresProfileProtection`.
- **Problem** Admission protection is derived from the MariaDB marker, non-JSON mode or history; exceptions parsing configuration before that decision and JSON startup failures can disable the plugin and allow play on a previously managed server.
- **Impact** Players can join with separation inactive, making current data ambiguous before normal startup returns.
- **Recommended fix** Reuse startup admission protection for previously managed JSON data and distinguish first-install failures from active managed data. Tear down partially registered services while retaining the guard.
- **Dependencies** None. **Related** P0-01, P1-06.
- **Regression risk** Medium — startup behavior and legacy data detection.
- **Validation** Check valid new and existing servers, malformed plugin YAML, failed group load, and failed startup after registration on disposable Paper.
- **Owner** PATCH-01 · Checkpoint A.

#### P1-02 · Queued administrative work lacks an execution-time permission check

- **Affected files and symbols** commands/ConfirmCommand.java `confirm`; internal/command/queue/CommandQueueManager.java `confirm`; `CommandQueuePayload`; queue producers under `commands/` and `commands/bulkedit/`.
- **Problem** Originating commands declare permissions, but the queued callback runs based on sender identity and code alone. The captured action has no authorization predicate or lifecycle validity check.
- **Impact** A pending destructive action can outlive the permission or sender session that authorized it.
- **Recommended fix** Bind the originating permission and relevant session/context to the queued action. Validate both at execution and retain sender scoping, timeout and one-time consumption.
- **Dependencies** None. **Related** P3-01.
- **Regression risk** Medium — several existing administrative entry points.
- **Validation** Use existing command fixtures to assert authorization is evaluated at execution for every producer, expiry and replacement work, and authorized actions run once.
- **Owner** PATCH-02 · Checkpoint B.

#### P1-03 · Editor save completion hides failures and leaves offline reload unsaved

- **Affected files and symbols** view/InventoryDataProvider.java `savePlayerInventoryData`, `updateOnlinePlayerInventoryData`, `writeInventoryDataToProfile`; handleshare/SingleShareWriter.java; listeners/InventoryViewListener.java `onInventoryClose`.
- **Problem** The save fans out inventory, armor and off-hand as independent operations, then converts failure to success. The offline path sets `loadOnLogin` on a working object and fails to persist it. Scheduled live apply sits outside the returned completion.
- **Impact** Partial edits, loss after cache eviction/restart and misleading completion.
- **Recommended fix** Write a coordinated change by canonical owner, use the persisted global-profile mutation, and include live apply or explicit deferral in the reported result. Surface a single failure at the command boundary.
- **Dependencies** PATCH-01, PATCH-03. **Related** P0-03, P1-04.
- **Regression risk** High — backend effects, mode ownership and persistence timing.
- **Validation** Persist offline edits across restart on both stores; inject failures and verify completion, retry behavior and distinct-owner scope.
- **Owner** PATCH-04 · Checkpoint C.

#### P1-04 · Stored inventory views pick a synthesized Survival profile

- **Affected files and symbols** view/InventoryDataProvider.java `loadInventoryDataFromProfileStorage`, `loadMVInvPlayerProfile`, `getSharableValue`; profile/container/ProfileContainer.java `getPlayerProfileNow`; profile/CachedProfileDataSource.java `getPlayerProfile`, `findPlayerProfile`.
- **Problem** World-container lookup returns a new profile for absent data, so the non-null Survival check always wins. Individual share lookups repeat owner selection and blocking joins on the common pool. Several stat failures become null, which the GUI displays as absence.
- **Impact** Blank or wrong data for mode-specific profiles, repeated work and misleading missing-data feedback.
- **Recommended fix** Use presence-aware storage and canonical ownership to choose supported stored mode candidates and load once per unique owner, via composed futures. Separate verified empty, unavailable and corrupt data. Extract one shared view/edit status formatter as the callers change.
- **Dependencies** PATCH-01, PATCH-03. **Related** P0-03, P1-03.
- **Regression risk** Medium — mixed group/world owner selection and display semantics.
- **Validation** Exercise missing data, stored Creative only, group-only data, common shares and a real read failure. Count loads by distinct profile and preserve the current live view.
- **Owner** PATCH-04 · Checkpoint C.

#### P1-05 · Bulk edits submit the entire selection at once and report before live refresh

- **Affected files and symbols** profile/bulkedit/BulkEditAction.java `execute`; profile/bulkedit/PlayerProfilesAggregator.java; commands/bulkedit/BulkEditCommand.java `runBulkEditAction`.
- **Problem** The action eagerly starts every key, which can exhaust the bounded MariaDB journal and queue. It decides which players to update before writes and completes after scheduling refresh rather than after refresh. Synchronous action errors and refresh failures are not counted consistently.
- **Impact** Large administrative changes can stop partway and leave misleading counts or stale live state.
- **Recommended fix** Submit bounded and ordered batches, keep explicit per-target outcomes, and revalidate live state when applying refresh. Show separate committed and failed results when only some changes succeed.
- **Dependencies** PATCH-01, PATCH-02, PATCH-03. **Related** P0-03.
- **Regression risk** Medium — mixed scope selection and online refresh.
- **Validation** Run batches above the queue capacity with failures and changing active profiles. Compare completion counts with verified terminal outcomes and restart state.
- **Owner** PATCH-06 · Checkpoint D.

#### P1-06 · Invalid group configuration can replace active ownership with a partial map

- **Affected files and symbols** profile/group/YamlWorldGroupManager.java `load`, `getGroupsFromConfig`, `deserializeGroup`; MultiverseInventories.java `reloadConfig`, `loadGroups`.
- **Problem** Malformed entries are skipped while valid entries are installed and the previous map is cleared. Incorrect list types yield partially populated groups; the file is saved before group validation. Reload can then report success with changed ownership.
- **Impact** A configuration typo can silently change which inventories a world uses.
- **Recommended fix** Parse and validate a candidate mapping before publishing or writing. Keep last valid state on reload failure and guard startup for existing profiles. Preserve valid references to unloaded worlds and established conflict rules.
- **Dependencies** PATCH-01. **Related** P1-01.
- **Regression risk** Medium — configured group ownership and legacy migration.
- **Validation** Use config/group fixtures for malformed mappings, legitimate empty groups, unloaded worlds and successful legacy migration. Assert active state survives failed reload.
- **Owner** PATCH-03 · Checkpoint E.

#### P1-07 · History command results need the same permission and session checks as menus

- **Affected files and symbols** commands/HistoryCommand.java `respond`; history/HistoryMenu.java `request`, `showInventory`, `showEnderChest`.
- **Problem** The menu request callback checks current access and origin, and click closures check current permission. The command callback `respond` only checks whether a player sender is online before delivering details.
- **Impact** A completed command lookup can disclose inventory details to a sender whose access changed while it was pending.
- **Recommended fix** Require current permission and a valid sender at deferred command delivery. Retain the menu's origin and navigation checks, read-only protection, and normal console output.
- **Dependencies** None. **Related** P1-02, P2-02.
- **Regression risk** Low — existing successful requests remain enabled.
- **Validation** Command and menu assertions for current access at delivery, stale callbacks, error paths, read-only navigation, and normal console output.
- **Owner** PATCH-07 · Checkpoint F.

#### P1-08 · One synchronous save failure can stop the shutdown save loop

- **Affected files and symbols** `MultiverseInventories.java:161` `onDisable`, `saveOnlinePlayers`; `handleshare/ShareHandler.java` `handleSharing`; `profile/StorageRuntime.java` `close`.
- **Problem** Shutdown gathers futures in one loop and joins them afterward. A synchronous capture or share exception exits the loop before later players are attempted and before the explicit join. The outer finally closes storage and the locator.
- **Impact** A failure scoped to one player can leave other players' managed changes unsaved during normal shutdown.
- **Recommended fix** Reuse the quit custody contract, isolate each player's synchronous and asynchronous results, await accepted saves within the shutdown policy and report failure at the owning operation. Preserve native and journal recovery.
- **Dependencies** None. **Related** P0-01, P0-02.
- **Regression risk** Medium — shutdown timing and resource closure.
- **Validation** An early player fails during capture or save. Later players finish saving before teardown, with recovery retained.
- **Owner** PATCH-01 · Checkpoint A.

#### P1-09 · Give can report items that did not fit or persist

- **Affected files and symbols** `commands/GiveCommand.java:93` `onGiveCommand`, `updatePlayerInventory`, `putItemInInventory`; `handleshare/SingleShareReader.java` and `SingleShareWriter.java`.
- **Problem** The live branch ignores the leftover map from `addItem`. The stored branch initializes a missing array locally, then writes the caller's original value. Both success paths report the requested amount. The live check compares raw world and mode rather than the canonical inventory owner.
- **Impact** Administrators get full success for partial, zero-fit or absent-profile grants. A request for an already live shared owner can update storage without updating the live inventory.
- **Recommended fix** Resolve the canonical per-share owner and active session, persist the new detached inventory, and report the amount actually applied or committed. Retain current limits and permissions.
- **Dependencies** PATCH-04, which inherits PATCH-01 and PATCH-03. **Related** P1-03, P1-04.
- **Regression risk** Medium — live and stored grants across shared owners.
- **Validation** Verify full, partial and zero fit, absent stored inventory, shared modes/worlds, a changed session during lookup and I/O failure on both stores.
- **Owner** PATCH-05 · Checkpoint I.

### P2

#### P2-01 · MariaDB warm state and player-name writes need scale measurements

- **Affected files and symbols** profile/MariaDbProfileStorage.java `readState`, `writePlayerNames`; profile/MariaDbLiveStorage.java constructor, `writePlayerNames`; profile/PlayerNamesMapper.java `saveObservedNames`.
- **Problem** The active backend warms every stored payload, and a dirty name index snapshots the whole map. The journal and database rewrite the index rather than updating changed rows. Offline profile corpus size and new-player rate determine the cost.
- **Impact** Heap, startup time, disk journal work and database writes grow with the full dataset.
- **Recommended fix** Measure retained heap, startup and name-update costs. If full-index changes dominate, implement an ordered per-name edit for routine observations and keep full replacement for rebuild/import. Retain existing warm reads until evidence warrants a distinct redesign.
- **Dependencies** PATCH-01. **Related** P1-05.
- **Regression risk** Medium — identity uniqueness and old journal records.
- **Validation** Measure representative corpus before/after and check rename, collision, restart and journal replay. Record investigation outcome if costs fit staging targets.
- **Owner** PATCH-08 · Checkpoint G.

#### P2-02 · History player browsing scans and sorts a large candidate set per page

- **Affected files and symbols** profile/MariaDbInventoryHistory.java `listPlayers`, `listLayouts`, `listInLayouts`, `cleanBefore`; history/HistoryMenu.java `offset`.
- **Problem** The player query builds distinct UUIDs, retrieves the latest label per UUID, sorts by name and offsets the result. Layout queries and pruning share the history queue with writes. Actual query plans and contention are unmeasured.
- **Impact** Deep browsing and retention may delay both administrative reads and captures at scale.
- **Recommended fix** Measure first and deep pages, pruning and capture together. Change only proven hotspots, preserving latest player names, stable ordering and the retention anchor. Avoid schema or paging contract changes without a measured need.
- **Dependencies** None. **Related** P1-07.
- **Regression risk** Medium if schema/query changes are justified.
- **Validation** Disposable MariaDB EXPLAIN and latency/rows-read baseline, then equivalence tests for renames, equal timestamps, stream anchors and payload cleanup.
- **Owner** PATCH-07 · Checkpoint F.

#### P2-03 · Legacy migration help implies importers are bundled

- **Affected files and symbols** commands/MigrateCommand.java `onMigrateCommand`; dataimport/DataImportManager.java `register`; src/main/resources/plugin.yml `softdepend`; docs/permissions.md.
- **Problem** No bundled importer implementations or registration callers exist in the checkout. Both linked resources resolve and identify Multiverse-Inventories as the destination. InventoryNexus compatibility requires a provider registration check. [Multiverse importer project metadata](https://api.modrinth.com/v2/project/multiverse-inventoriesimporter), [Multiverse import documentation](https://mvplugins.org/inventories/how-to/import-playerdata/)
- **Impact** Admins can mistake generic importer support for built-in support and waste a migration window.
- **Recommended fix** Describe provider registration accurately and verify help links. Retain the extension API and soft dependencies while their external ordering role is unresolved.
- **Dependencies** None. **Related** P3-02.
- **Regression risk** Low — help and documentation only.
- **Validation** Verify no-provider feedback and a registered test provider. Confirm permissions, tab completion and legitimate import workflow.
- **Owner** PATCH-09 · Checkpoint H.

#### P2-04 · CI does not run the existing MariaDB tests

- **Affected files and symbols** build.gradle `mariaDbTestsEnabled`, `test`; .github/workflows/build.yml; src/test/java/.../profile/MariaDbProfileStorageTest.kt and MariaDbInventoryHistoryTest.kt.
- **Problem** CI provisions Java alone. The integration suite is gated by MariaDB environment variables, so ordinary builds omit database contract and history cases.
- **Impact** SQL migrations, queue interactions and retention regressions can pass pull-request validation.
- **Recommended fix** Add a disposable MariaDB service job and reuse the existing test classes. Report tests and skip counts so missing service configuration is visible. Keep the ordinary build path fast.
- **Dependencies** None. **Related** P0-01, P1-03, P2-01, P2-02.
- **Regression risk** Low — CI configuration and test support.
- **Validation** Both default and DB-enabled runs pass. Require both SQL suites to execute with zero environment-related skips.
- **Owner** TEST-01 · Checkpoint T.

### P3

#### P3-01 · The old command-queue result type has no callers

- **Affected files and symbols** internal/command/queue/RunQueuedFailedReason.java; internal/locale/MVCorei18n.java; src/main/resources/multiverse-core_{en,zh}.properties.
- **Problem** The old queue enum and its three keys only appear in their declarations and mappings. The active queue reports directly through its issuer.
- **Impact** Extra dead result and locale paths around the active confirmation flow.
- **Recommended fix** Delete the internal enum and its three locale keys after a final reference check.
- **Dependencies** None. **Related** P1-02.
- **Regression risk** Low — internal queue and locale only.
- **Validation** Run command and locale checks and search the full repository for retired symbols.
- **Owner** PATCH-02 · Checkpoint B.

#### P3-02 · Architecture reads like the imported tree and obscures live recovery boundaries

- **Affected files and symbols** docs/architecture.md baseline map, docs/migration.md storage and checkpoint sections; build.gradle; MultiverseInventories.java.
- **Problem** The top architecture map mixes a historical Core-dependent bootstrap and obsolete paths with a current architecture section. Storage guidance is split across dated evidence and current instructions.
- **Impact** Fresh implementation sessions can follow obsolete class names or repeat already-completed integration work.
- **Recommended fix** Label the baseline as historical and put the current bootstrap, backend, verification status and supported migration entry points first. Preserve historical evidence and provenance.
- **Dependencies** PATCH-01, PATCH-04, PATCH-03. **Related** P2-03.
- **Regression risk** Low — documentation.
- **Validation** Check symbols and paths against implemented code and distinguish current test results from prior live runs.
- **Owner** PATCH-09 · Checkpoint H.

#### P3-03 · Unused configuration and generated files remain in the repository

- **Affected files and symbols** internal/config/handle/MemoryConfigurationHandle.java; config/mv_checks.xml; .kotlin/errors/errors-1796351367966.log; .gitignore; root config.yml; src/test/java/org/mvplugins/multiverse/inventories/profile/ProfileContainerTest.kt.
- **Problem** The memory configuration builder has no in-tree consumers or registration annotations. The inherited Checkstyle config has no Gradle or CI consumer. The tracked Kotlin log is generated. The root `config.yml` is a disconnected group example and `ProfileContainerTest` contains no tests.
- **Impact** Extra diagnostic and build clutter, with an unused internal config abstraction to rediscover.
- **Recommended fix** Remove the memory handle after checking linkage, the inactive Checkstyle rules and orphaned comments, the root group example and the empty test shell. Untrack and ignore generated Kotlin diagnostics.
- **Dependencies** None. **Related** P3-02.
- **Regression risk** Low — internal files with an explicit linkage check.
- **Validation** Inspect HK2 descriptors and serialization registrations, run config/injection tests and verify the shaded artifact builds.
- **Owner** PATCH-09 · Checkpoint H.

## 3. Quick Wins

`PATCH-09` batches the inactive internal config handle, inherited build configuration and generated diagnostic under P3-03, then updates the current architecture map under P3-02. The retired queue enum and its keys belong with P3-01 in `PATCH-02`. `PATCH-04` removes the unused holder import while updating the editor. The same cleanup batch removes the unreferenced group example and empty test shell.

## 4. Redundancy Removal & Code Cleanup

| ID | File and symbol | Status and rationale | Patch | Verification and benefit |
|---|---|---|---|---|
| C01 | `internal/command/queue/RunQueuedFailedReason.java`; `internal/locale/MVCorei18n.java` `QUEUECOMMAND_NOCOMMANDINQUEUE`, `QUEUECOMMAND_INVALIDOTP`, `QUEUECOMMAND_COMMANDEXECUTIONERROR`; `src/main/resources/multiverse-core_en.properties` and `multiverse-core_zh.properties` matching keys | Confirmed internal dead branch (P3-01) | PATCH-02 | Search registrations, callers and locale keys, then test confirmation and locales. Removes the old result mapping. |
| C02 | `view/ModifiableInventoryHolder.java` unused `MultiverseInventories` import | Confirmed unused (P0-03) | PATCH-04 | Compile. Removes an extra import. |
| C03 | `view/InventoryDataProvider.java` `loadMVInvPlayerProfile`, old `getSharableValue` and common-pool join chain, blanket `exceptionally` in `savePlayerInventoryData`; `commands/InventoryViewCommand.java` and `commands/InventoryModifyCommand.java` duplicate `getStatusMessage` | Confirmed after replacement (P1-03, P1-04) | PATCH-04 | Check callers and both modes of the editor/view, then run storage tests. Removes misleading fallbacks and duplicate formatting. |
| C04 | `internal/config/handle/MemoryConfigurationHandle.java` and its `Builder` | Confirmed unused in checkout (P3-03) | PATCH-09 | Check HK2 descriptors, serialization and documented external use before deletion. Removes unused internal config abstraction. |
| C05 | `config/mv_checks.xml`; obsolete Checkstyle suppression comments in `internal/locale/MVCorei18n.java` and `internal/locale/message/MessageReplacement.java` | Confirmed unbound by repository build and CI (P3-03) | PATCH-09 | Check IDE references and programmatic registrations. Remove orphaned comments with the rules. Removes misleading tooling config. |
| C06 | `.kotlin/errors/errors-1796351367966.log`; `.gitignore` | Confirmed tracked generated log (P3-03) | PATCH-09 | Check Git status and new ignore behavior. Retires generated noise. |
| C07 | `docs/architecture.md` inherited bootstrap/storage table and `docs/migration.md` active migration references | Confirmed obsolete current-facing context (P3-02) | PATCH-09 | Verify classes, runtime names and commands. Keep historical evidence. Reduces repeated exploration. |
| C08 | `src/main/resources/plugin.yml` legacy importer `softdepend`; `dataimport/DataImportManager.java` registration and `AbstractDataImporter.java` | External use unverified (P2-03) | Deferred; PATCH-09 corrects help | External providers may need registration and plugin ordering. Preserve both until an integration consumer audit establishes an unused entry. |
| C09 | `internal/utils/text/ChatTextFormatter.java` fallback, `listeners/SpawnChangeListener.java` platform adapters and `share/Sharables.java` reflective compatibility | Deferred platform-dependent code | Deferred | The checkout includes version fallbacks and indirect registration. Verify the supported server matrix before proposing deletion. |
| C10 | `build.gradle` optional dependencies, especially DiscordSRV; `libs` relocation/notice paths in `shadowJar` and `processResources` | Retained based on use | — | AdvancementDonePaperHelper imports DiscordSRV, optional hooks link other APIs and shading isolates libraries. No confirmed removable dependency from this review. |
| C11 | root `config.yml` example `groups.group1` and `groups.group2` | Confirmed outside resource processing, runtime config and current docs (P3-03) | PATCH-09 | Confirm no packaging and documentation consumers. Removes a misleading configuration candidate. |
| C12 | `src/test/java/org/mvplugins/multiverse/inventories/profile/ProfileContainerTest.kt` `ProfileContainerTest` | Confirmed no tests or references (P3-03) | PATCH-09 | Check test discovery and existing storage contract cases. Removes an empty shell. |
| C13 | `commands/GiveCommand.java` `putItemInInventory` void result | Replaced by the grant operation that returns updated contents and fit count (P1-09) | PATCH-05 | Check the live/stored grant suites and retire the old fill path in the same change. |

C01–C07 and C11–C13 have explicit execution instructions and checkpoints. Leave the persistent profile keys, established deprecated file adapters, native checkpoints and history retention anchors in place. JAR notices and optional platform paths serve current compatibility or attribution requirements.

## 5. Shared Testing Infrastructure & Reusable Test Harnesses

| Existing infrastructure | Reuse and proposed change | Consumers |
|---|---|---|
| `TestWithMockBukkit.kt`, `MockBukkitTest.kt`, `mock/MVServerMock.java`, `mock/MVWorldMock.java`, `commands/AbstractCommandTest.kt` | Extend existing transition, group, command and history tests at the affected paths. Use existing YAML and playerdata fixtures. Keep any fault stub local to its suite until a second caller demonstrates a need. | PATCH-01 through PATCH-07, TEST-02 |
| `ProfileStorageContractTest.kt`, `MariaDbProfileStorageTest.kt`, `MariaDbInventoryHistoryTest.kt`, `OrderedDatabaseExecutorTest.kt`, `FilePerformanceTest.kt` | Reuse JSON/SQL contract coverage and existing loops and queue assertions. Attach a disposable DB service job in `.github/workflows/build.yml` through the existing `build.gradle` environment gate. Test readiness, execution and zero environment skips. | TEST-01, PATCH-01, PATCH-04, PATCH-06, PATCH-07, PATCH-08, TEST-02 |
| Disposable Paper and MariaDB setup | Reuse available local or staging fixtures and a disposable player-data copy for real events and restarts. Use temporary dataset generation and SQL EXPLAIN for investigation. | A, C, F, G, Z |

`TEST-01` adds CI provisioning for the existing integration tests. The other patches can use the current local test contract immediately. A second framework, per-fix server harness and permanent benchmark framework would duplicate existing coverage.

## 6. Dependency Analysis & Patch Grouping

- `PATCH-01` pairs the transition outcome with outgoing storage acceptance and startup admission. Fixing checkpoint ownership alone would still permit a failed JSON save to strand the source inventory. The same patch isolates failures at quit and shutdown. The first checkpoint uses current local tests while CI provisioning proceeds independently.
- `PATCH-04` owns the admin editor and its authoritative detail view together. The editor must operate on the same owner mapping it displays, and its tests build on the transition contract. `PATCH-06` independently owns bulk orchestration once the transition and confirmation changes are present. The common live validation can run after both land.
- `PATCH-02` owns destructive authorization and the dead queue result. `PATCH-07` owns history result authorization and query measurements. Those paths can progress on distinct files. `PATCH-03` owns safe activation of valid and invalid group changes after the custody repair. The importer help moves with the architecture and migration documentation in PATCH-09. `PATCH-05` follows the editor so grants can reuse canonical owner and live-session checks.
- `PATCH-08` follows custody changes to measure the resulting journal work once. `PATCH-09` follows the code it documents. Independent entries can proceed in separate worktrees where the table allows. Integrate overlapping locale or test edits in sequence and rerun that suite. The independent final pass uses one staged matrix focused on interactions.

## 7. Preferred Implementation Run Order

Start with custody, then establish safe group activation before using the ownership contract in the editor and grant path. The table identifies independent work. Use separate worktrees for parallel execution and apply the same prompts in order when using one checkout. Model names and reasoning levels follow the Codex settings available for this review. If an earlier chat is unavailable, the same prompt works in a fresh chat against the current checkout.

### Implementation Run Order Summary

| Run Order | Patch ID | Patch Title | Included Finding IDs | Prerequisites | Complexity | Regression Risk | Recommended Model | Reasoning Effort | Execution Mode | Codex Chat |
|---:|---|---|---|---|---|---|---|---|---|---|
| 1 | PATCH-01 | Secure outgoing inventory and startup admission | P0-01, P0-02, P1-01, P1-08 | None | High | High | GPT6.2 Sol | High | Run first for dependent work. Checkpoint A gates PATCH-03. | Start a fresh Codex chat |
| 2 | PATCH-02 | Revalidate queued command authorization | P1-02, P3-01 | None | Medium | Medium | GPT6.2 Sol | Medium | Parallel with PATCH-01 and TEST-01 in separate worktrees. | Start a fresh Codex chat |
| 3 | TEST-01 | Run the existing MariaDB suite in CI | P2-04 | None | Low | Low | GPT6.2 Sol | Low | Parallel with PATCH-01 and PATCH-02 in separate worktrees. | Start a fresh Codex chat |
| 4 | PATCH-03 | Protect group-policy activation | P0-04, P1-06 | PATCH-01 and A | High | High | GPT6.2 Sol | High | Sequential after A. Checkpoint E gates PATCH-04 and PATCH-06. | Start a fresh Codex chat |
| 5 | PATCH-04 | Make inventory viewing and editing owner-aware | P0-03, P1-03, P1-04 | PATCH-01 and A; PATCH-03 and E | High | High | GPT6.2 Sol | High | Sequential after E. Checkpoint C gates PATCH-05 and combined admin validation. | Start a fresh Codex chat |
| 6 | PATCH-05 | Report and persist actual item grants | P1-09 | PATCH-04 and C | Medium | Medium | GPT6.2 Sol | Medium | Sequential after C. Can run with PATCH-06 if edits stay in distinct files. | Continue in PATCH-04's Codex chat |
| 7 | PATCH-06 | Bound bulk profile edits and report terminal outcomes | P1-05 | PATCH-01 and A; PATCH-02 and B; PATCH-03 and E | Medium | Medium | GPT6.2 Sol | Medium | Can implement alongside PATCH-04 in separate files. Checkpoint D follows C. | Start a fresh Codex chat |
| 8 | PATCH-07 | Unify history access checks and measure SQL browsing | P1-07, P2-02 | None | Medium | Medium | GPT6.2 Sol | Medium | Parallel with PATCH-04 and PATCH-03. Measure before any SQL optimization. | Start a fresh Codex chat |
| 9 | PATCH-08 | Measure MariaDB working set and name-index writes | P2-01 | PATCH-01 and A | Medium | Medium | GPT6.2 Sol | Medium | Sequential within the PATCH-01 chat. Parallel with PATCH-07 on separate fixtures. | Continue in PATCH-01's Codex chat |
| 10 | PATCH-09 | Remove inactive files and update operator guidance | P2-03, P3-02, P3-03 | PATCH-01 through PATCH-05 | Low | Low | GPT6.2 Sol | Low | Sequential after the listed patches. | Start a fresh Codex chat |
| 11 | TEST-02 | Validate the final build on disposable Paper | None | PATCH-01 through PATCH-09; TEST-01 | Medium | Low | GPT6.2 Sol | Medium | Final manual checkpoint after all prior checks and integration. | Start a fresh Codex chat |

### Patch and test details

#### PATCH-01 — Secure outgoing inventory and startup admission

- **Run Order:** 1
- **Included Findings:** P0-01, P0-02, P1-01, P1-08
- **Prerequisites:** None
- **Grouping Rationale:** Treat transition outcome, persistence and startup protection as one data-integrity change.
- **Expected Scope:** ShareHandler, ShareHandleListener, PlayerInventoryCheckpoints, MultiverseInventories, StorageRuntime and both profile stores.
- **Testing Infrastructure:** Reuse TestWithMockBukkit, WorldChangeTest, GameModeChangeTest, ProfileStorageContractTest and the MariaDB suites.
- **Validation Requirements:** Checkpoint A. Verify ownership and recovery on both stores, startup and shutdown.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Model Rationale:** High fits one cohesive change spanning Bukkit lifecycle, persistence and restart.

**Chat Rationale:** The storage and lifecycle contracts are the focus of this chat.

**Implementation Prompt — Start a fresh Codex chat**

```text
Secure InventoryNexus inventory custody and managed startup on Paper. Retain standalone operation and optional Multiverse-Core support. This patch has no code prerequisites. In handleshare/ShareHandler.handleSharing and listeners/ShareHandleListener, the JSON path replaces live data before outgoing persistence, and MariaDB can accept separate journal edits for different outgoing owners. The veto path returns an indistinguishable successful future and callers can stamp the destination owner or clear a pending join load without applying it. Optional last-location failures can abort quit persistence or escape teleport's failure handling. In MultiverseInventories.onEnable and profile/StorageRuntime.requiresProfileProtection, a config load error or ordinary JSON startup failure can leave existing managed servers admitting players with separation unavailable.

Implement an explicit internal outcome for applied, unchanged and vetoed transitions and preserve the public share event and veto contract. Only advance ownership, pending join state and native checkpoint metadata after the matching transition outcome. Make outgoing custody explicit before replacing live data. Reuse a single DatabaseState.Edit and the existing MariaDB journal for a multi-owner transition where possible. For JSON preserve atomic per-file publication and native recovery, with a clear partial-write and retry contract across files. Preserve optional location updates while ensuring their failure cannot silently suppress active inventory custody. Reuse the login guard for previously managed JSON and SQL data, retaining first-install behavior and unwinding partial initialization. Keep the optional adapter, public interfaces, native checkpoint metadata and existing file/schema formats compatible. Keep command GUIs, group activation and history SQL outside scope. Measure the server-thread impact of cold JSON operations and queued I/O. Safely defer or reject a change if acceptance would exceed the staging tick budget. Preserve the public handleSharing future contract through an adapter if needed. In MultiverseInventories.saveOnlinePlayers, attempt every player even when one throws synchronously, then drain accepted saves before teardown and preserve recovery.

Extend WorldChangeTest, GameModeChangeTest, ProfileStorageContractTest, PlayerInventoryCheckpointsTest and MariaDbProfileStorageTest using existing MockBukkit and disposable MariaDB support. Verify confirmed success, read/append/write failures, capacity, vetoes, quit, one synchronous shutdown save failure followed by successful saves for other players, and crash/restart preserve one authoritative active owner and recoverable outgoing values. On disposable Paper verify the post-world-change case and JSON startup guard. Run Gradle build and targeted source/config/static checks.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-02 — Revalidate queued command authorization

- **Run Order:** 2
- **Included Findings:** P1-02, P3-01
- **Prerequisites:** None
- **Grouping Rationale:** Every confirmation producer can use the same execution-time decision and queue cleanup.
- **Expected Scope:** ConfirmCommand, internal/command/queue, queue producers, three queue locale strings.
- **Testing Infrastructure:** Reuse AbstractCommandTest, PermissionBundlesTest and LocaleTest.
- **Validation Requirements:** Checkpoint B. Verify current authorization, queue lifecycle and locale cleanup.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium covers one authorization decision and its finite set of producers.

**Chat Rationale:** The confirmation queue has separate code and focused command tests.

**Implementation Prompt — Start a fresh Codex chat**

```text
Require current authorization for queued InventoryNexus commands. This patch has no code prerequisites. Inspect ConfirmCommand, CommandQueueManager, CommandQueuePayload and every addToQueue producer under commands/ before modifying. Origin commands have scoped permissions while queue execution currently checks sender and confirmation code alone. Bind the originating authorization and relevant sender/session validity to the pending operation and evaluate them immediately before invoking its callback. Keep timeout, same-sender scoping, replacement, single consumption, existing command permissions and success behavior. Use the existing command fixture to assert execution invokes current authorization for all producers and confirm authorized, expired and replaced action behavior.

Remove internal/command/queue/RunQueuedFailedReason.java and its three unused MVCorei18n keys and English/Chinese multiverse-core properties entries after checking repo references, aliases and service descriptors. Keep other locale keys. Run targeted command/locale tests, build and static reference checks. Restrict changes to confirmation, its producers and those resource entries.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### TEST-01 — Run the existing MariaDB suite in CI

- **Run Order:** 3
- **Included Findings:** P2-04
- **Prerequisites:** None
- **Grouping Rationale:** The existing suites already use a common environment contract and need CI provisioning.
- **Expected Scope:** Build workflow and existing database-test configuration.
- **Testing Infrastructure:** Reuse MariaDbProfileStorageTest and MariaDbInventoryHistoryTest against a disposable service.
- **Validation Requirements:** Checkpoint T. Both SQL suites execute without environment skips and the ordinary build still passes.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Low

**Model Rationale:** Low fits a small CI change using the current database fixture and tests.

**Chat Rationale:** The CI change only needs the build configuration and database fixture contract.

**Testing Prompt — Start a fresh Codex chat**

```text
Add MariaDB CI coverage to InventoryNexus. This task has no code prerequisites. InventoryNexus has MariaDbProfileStorageTest and MariaDbInventoryHistoryTest, enabled through INVENTORYNEXUS_TEST_MARIADB_PORT, _DATABASE, _USERNAME and _PASSWORD, with the full INVENTORYNEXUS_TEST_MARIADB_ prefix documented in docs/architecture.md. Verify the current build.gradle test gating and .github/workflows/build.yml. Add a separate job with a disposable health-checked MariaDB service and use the existing Gradle wrapper, JDK 21 and environment contract. Keep the fast default build/artifact job and capture JUnit XML. Check nonzero counts for each expected suite and zero environment skips to prove both suites executed with zero environment-related skips. Keep credentials scoped to the test service. Reuse the existing integration tests and their cleanup. Run Gradle build in default and SQL-enabled modes, validate workflow YAML and report local and hosted execution status independently. Keep production code and database formats outside scope.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-03 — Protect group-policy activation

- **Run Order:** 4
- **Included Findings:** P0-04, P1-06
- **Prerequisites:** PATCH-01 and A
- **Grouping Rationale:** Valid and invalid settings go through the same activation boundary.
- **Expected Scope:** MultiverseInventories, group managers, owner-affecting config and group mutations.
- **Testing Infrastructure:** Reuse ConfigTest, WorldGroupManagerTest and the existing group command fixtures.
- **Validation Requirements:** Checkpoint E. Verify valid and invalid policy activation on both stores.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Model Rationale:** High fits configuration migration and ownership protection across entry points.

**Chat Rationale:** Group publication, migration and command behavior warrant focused context after the custody fix.

**Implementation Prompt — Start a fresh Codex chat**

```text
Protect live inventories when InventoryNexus group policy changes. Verify managed startup admission is guarded and transitions secure outgoing custody before advancing ownership. In YamlWorldGroupManager.load/getGroupsFromConfig/deserializeGroup and MultiverseInventories.reloadConfig, validate a full candidate before writing or replacing group ownership. Keep the active map and effective config after a failed reload and give the administrator the exact invalid field or group. Preserve a legitimate empty group configuration, configured unloaded worlds, existing overlap policy, optional integrations and legacy migrations. Compare effective live owners before valid owner-changing group or configuration activation. Check YAML reload, add/remove/update commands and prompts, direct config mutation and the WorldGroupManager API for publication before old custody is secured. Reuse the transition boundary for a safe handoff or defer those changes until affected sessions drain and save. Keep harmless settings live and explain maintenance requirements. Ensure the previous effective policy remains active after rejection.

Reuse ConfigTest, WorldGroupManagerTest and MockBukkit command fixtures, covering malformed config, valid legacy input and reloading with unloaded world names. On disposable Paper with each backend, verify two distinct populated owners preserve contents through a valid reload, group command, quit and restart. Run Gradle build and config/resource reference checks.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-04 — Make inventory viewing and editing owner-aware

- **Run Order:** 5
- **Included Findings:** P0-03, P1-03, P1-04
- **Prerequisites:** PATCH-01 and A; PATCH-03 and E
- **Grouping Rationale:** Reading, editing and closing a GUI must agree on the profile that owns each displayed slot.
- **Expected Scope:** InventoryDataProvider, InventoryGUIHelper, holders, view/modify commands, InventoryViewListener and narrow persistence API use.
- **Testing Infrastructure:** Reuse MockBukkit command/inventory fixtures, profile contract and SQL suites.
- **Validation Requirements:** Checkpoint C. Verify item conservation, accurate owners, offline restart and terminal reporting.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Model Rationale:** High fits the coupled GUI, session, persistence and item-transfer behavior.

**Chat Rationale:** The editor needs focused item-transfer and persistence context while reusing the owner contract.

**Implementation Prompt — Start a fresh Codex chat**

```text
Make the InventoryNexus inventory view and editor preserve authoritative per-share owners. The current view/InventoryDataProvider chooses Survival via ProfileContainer.getPlayerProfileNow, which synthesizes absent profiles. Replace that probe with presence-aware reads via ProfileDataSource.findPlayerProfile and canonical group/world and mode resolution. Resolve each unique owner once, compose futures without blocking a common-pool thread, and accurately report absent versus unavailable data. Keep live views and existing title/permission contracts. Extract the duplicate status formatting in InventoryViewCommand and InventoryModifyCommand as part of updating these consumers.

Verify group policy cannot change the owner of live inventory without a transition or safe session drain. Verify the ShareHandler/ShareHandleListener durability fix is present, with explicit transition outcomes, stable owner metadata and coordinated MariaDB journal writes. In the editor bind target UUID, original state and per-share owners so unchanged close writes nothing and an active world/mode, concurrent update or second editor cannot overwrite unrelated values. Put an explicit custody policy around item transfers, retry and conflict handling so nobody loses items or receives copies when an edit is refused or the target disconnects. Keep restricted equipment and padding slots and read-only protection. Verify current view/modify permission and viewer session before opening the deferred GUI, and verify modify permission again before committing. Save captured field changes by canonical owner, persist pending offline reload through modifyGlobalProfile, and make result completion include the applied action or reported deferral. Revalidate permissions and affected live ownership on the server thread at the relevant boundary. Remove the unused MultiverseInventories import in ModifiableInventoryHolder and retire the superseded synthesized probe, common-pool reads and duplicate error swallowing within this path. Preserve existing public methods or provide a compatible adapter within their current contract.

Reuse MockBukkit and the storage contract/MariaDB tests. Verify Creative-only and group-only stored data, missing versus failed reads, unchanged close, competing edits, ownership changes, item conservation in all completion paths and offline edit across a restart on both backends. Use a disposable Paper server to verify supported inventory interactions and admin feedback. Run Gradle build and static checks on changed callers, permission checks and asynchronous continuations.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-05 — Report and persist actual item grants

- **Run Order:** 6
- **Included Findings:** P1-09
- **Prerequisites:** PATCH-04 and C
- **Grouping Rationale:** Both grant paths should agree on owner and accepted quantity.
- **Expected Scope:** GiveCommand, existing owner and persistence entry points, focused command tests and related locale keys.
- **Testing Infrastructure:** AbstractCommandTest, MockBukkit, ProfileStorageContractTest and the disposable MariaDB fixture.
- **Validation Requirements:** Checkpoint I. Verify quantities and persistence through fit, absence, failure and context cases.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits one command with existing owner and persistence contracts.

**Chat Rationale:** Reuse canonical owner and live-session code while the inventory command context is current.

**Implementation Prompt — Continue in PATCH-04's Codex chat**

```text
Make /inventorynexus give report and persist the items actually accepted. Verify ShareHandler/ShareHandleListener preserve authoritative ownership and that view/InventoryDataProvider uses presence-aware per-share owners and terminal results. Inspect GiveCommand.onGiveCommand, updatePlayerInventory, putItemInInventory and the SingleShareReader/Writer contracts. The live path ignores addItem leftovers, the stored path loses the newly allocated missing-inventory array, and both report the request size.

Use established canonical owner selection for the live or stored branch. Revalidate active owner and session before a live mutation. Use the existing storage edit contract for detached changes and report the amount applied or committed, with durable load-on-login state where applicable. Preserve world/group and mode semantics, item-component parsing, permissions and the amount cap. Report zero and partial fit clearly. Replace the old void fill helper and keep other administrator entry points outside scope.

Reuse existing command and storage suites and disposable MariaDB. Cover absence, full/partial/zero fit, stack limits, cross-world or mode shared ownership, owner change during lookup, save failure and offline restart. Verify counts against actual items. Run targeted tests, Gradle build and static checks of permission and locale entries.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-06 — Bound bulk profile edits and report terminal outcomes

- **Run Order:** 7
- **Included Findings:** P1-05
- **Prerequisites:** PATCH-01 and A; PATCH-02 and B; PATCH-03 and E
- **Grouping Rationale:** Bulk scheduling and the truthful completion contract belong in one edit.
- **Expected Scope:** profile/bulkedit and commands/bulkedit/BulkEditCommand.
- **Testing Infrastructure:** Reuse MockBukkit commands and the bounded MariaDB/profile contract tests.
- **Validation Requirements:** Checkpoint D. Verify bounded admission and terminal counts through restart.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits a contained scheduling, refresh and reporting change.

**Chat Rationale:** Bulk orchestration differs from session editing and benefits from its own scope.

**Implementation Prompt — Start a fresh Codex chat**

```text
Bound InventoryNexus bulk edits and report terminal per-target outcomes. Verify InventoryNexus already has outgoing transition protection, explicit owner tracking and execution-time authorization of queued operations. Verify group changes preserve or defer live ownership before activation. In profile/bulkedit/BulkEditAction.execute and PlayerProfilesAggregator, the entire selection starts at once and the summary arrives after live refresh is scheduled. Bound admissions so batches larger than the MariaDB queue can finish, preserve per-player order, and report terminal outcomes from storage and any relevant live refresh. Revalidate online UUID and affected active owner on the server thread before refresh, so the current state is never applied from a stale selection. Count synchronous and asynchronous failures and clarify partially committed results. Keep command permissions and scope/mode selection intact. Do not change the GUI editor, confirmations or database queue limits.

Use existing MockBukkit command coverage, OrderedDatabaseExecutorTest and the disposable database suites. Validate over-capacity selection, success and failure counts, refresh after a context change, and records after restart. Run Gradle build and inspect changed future chains for rejection and shutdown behavior.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-07 — Unify history access checks and measure SQL browsing

- **Run Order:** 8
- **Included Findings:** P1-07, P2-02
- **Prerequisites:** None
- **Grouping Rationale:** The same history-browser paths need safe async delivery and representative query validation.
- **Expected Scope:** HistoryCommand, HistoryMenu, MariaDbInventoryHistory and tests.
- **Testing Infrastructure:** Reuse HistoryMenuTest, HistoryCommandTimeTest and MariaDbInventoryHistoryTest.
- **Validation Requirements:** Checkpoint F. Verify command delivery and menus, and preserve query and retention behavior.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits a narrow callback change and repeatable database measurements.

**Chat Rationale:** History permission and query behavior have distinct entry points and data.

**Implementation Prompt — Start a fresh Codex chat**

```text
Protect deferred InventoryNexus history command results and measure browser query cost. This task has no code prerequisites. Inspect HistoryCommand.respond and retain the existing permission and origin checks in HistoryMenu.request and navigation. Enforce current permission and a valid sender session at command result delivery. Preserve the console path and existing permission name, ordering, read-only slots and captured-owner comparison semantics. Share only equivalent callback behavior. Reuse HistoryMenuTest and existing command fixtures to verify allowed output, current access checks and stale result handling.

On disposable MariaDB, measure listPlayers, listLayouts, listInLayouts and cleanBefore with representative player/history counts. Record EXPLAIN, elapsed and rows read where available for first/deep pages and after writes/pruning. listPlayers derives distinct players and latest labels before the page is returned, and all work shares the capture queue. Constrain any SQL change to demonstrated hotspots and preserve chronological snapshot order with ID ties, latest labels, retention anchors and payload cleanup. A documented baseline and no query change are an acceptable outcome when the budget is met. Use the existing MariaDbInventoryHistoryTest and avoid a new permanent benchmark harness. Run Gradle build and changed SQL, permission and reference checks.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-08 — Measure MariaDB working set and name-index writes

- **Run Order:** 9
- **Included Findings:** P2-01
- **Prerequisites:** PATCH-01 and A
- **Grouping Rationale:** Measure the startup footprint first, then isolate a proven write amplification issue.
- **Expected Scope:** MariaDbProfileStorage, MariaDbLiveStorage, DatabaseState/DatabaseJournal, PlayerNamesMapper and storage tests.
- **Testing Infrastructure:** Use the existing disposable MariaDB suite and ephemeral synthetic profile data.
- **Validation Requirements:** Checkpoint G. Measure startup, heap and writes, and verify replay if behavior changes.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits measurement and a conditional ordered storage edit.

**Chat Rationale:** Reuse journal format and write acceptance context while measuring downstream cost.

**Implementation Prompt — Continue in PATCH-01's Codex chat**

```text
Measure InventoryNexus MariaDB warm-state and name-index costs. Verify MariaDB writes use coordinated journal batches for transitions and can replay existing pending data. Inspect MariaDbProfileStorage.readState/writePlayerNames, MariaDbLiveStorage warm state, DatabaseState/DatabaseJournal and PlayerNamesMapper.saveObservedNames. With the existing disposable MariaDB test setup, generate a repeatable representative corpus, measure startup time and retained heap, and record name-update journal bytes, SQL rows written and latency at two corpus sizes. Ordinary name observations currently snapshot and replace the whole index. If measured write amplification warrants work, use a per-name ordered edit for ordinary changes while retaining full replacement for rebuild/import; preserve identity, collision checks, rename ordering and compatibility with previous journal entries. Record warm working-set limits for staging and leave an unproven warm-cache or backend redesign out of scope. Reuse the JDBC storage and player-name tests. Verify restart, old replay, rename/collision invariants and before/after counts. Run Gradle build and storage/static checks.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-09 — Remove inactive files and update operator guidance

- **Run Order:** 10
- **Included Findings:** P2-03, P3-02, P3-03
- **Prerequisites:** PATCH-01 through PATCH-05
- **Grouping Rationale:** Batch low-risk removals with the architecture and migration guidance, including the importer help that describes external support.
- **Expected Scope:** Inactive config and test files, MigrateCommand, operator help, and architecture/migration notes.
- **Testing Infrastructure:** Reuse ConfigTest, InjectionTest, LocaleTest, AbstractCommandTest and the shaded build.
- **Validation Requirements:** Checkpoint H. Verify each removal, importer feedback, test discovery and shaded resources.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Low

**Model Rationale:** Low fits reference-checked removal and documentation.

**Chat Rationale:** A fresh lightweight chat can check references and current docs against the integrated tree.

**Implementation Prompt — Start a fresh Codex chat**

```text
Remove verified inactive InventoryNexus files and update the architecture guide. Verify transition custody and JSON startup admission are explicit, inventory editing uses canonical owners, group reload validates before activating, GiveCommand follows canonical owners and reports actual accepted quantities, and obsolete queue locale keys have been removed. Confirm internal/config/handle/MemoryConfigurationHandle.java has no project, HK2, serialization, or documented external uses and remove it if those checks hold. Verify config/mv_checks.xml has no active Gradle, IDE or CI consumers, then remove it and any orphaned suppression comments in internal/locale/MVCorei18n.java and internal/locale/message/MessageReplacement.java after checking actual use. Remove the tracked .kotlin/errors/errors-1796351367966.log and add an ignore rule for Kotlin diagnostics. Remove root config.yml after checking documentation and packaging for consumers, then remove src/test/java/org/mvplugins/multiverse/inventories/profile/ProfileContainerTest.kt after confirming it contains no tests and has no suite selection references. Verify the existing storage and config tests still run. Keep licenses and dependency notices and avoid unrelated formatting. Refresh docs/architecture.md and the storage and recovery sections of docs/migration.md to lead with the current standalone and optional Multiverse architecture, storage acceptance and restart requirements. Preserve historical baseline and validation evidence with dated labels.

MigrateCommand advertises three named legacy sources, while DataImportManager has a provider registry with no bundled concrete provider. Inspect README, docs/permissions.md, docs/migration.md and help strings and make provider registration and availability explicit. Verify link destinations before retaining them. Preserve public importer registration and existing soft dependency ordering while external usage remains unresolved. Verify output with no provider and with a registered test provider using the existing command fixture. Verify paths and class names, run ConfigTest, InjectionTest, LocaleTest, Gradle build and static reference checks.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### TEST-02 — Validate the final build on disposable Paper

- **Run Order:** 11
- **Included Findings:** None
- **Prerequisites:** PATCH-01 through PATCH-09; TEST-01
- **Grouping Rationale:** Run the combined regression once with all changes installed.
- **Expected Scope:** Existing test suites, shaded JAR and disposable servers.
- **Testing Infrastructure:** Reuse MockBukkit, database suites and existing Paper/Java client fixtures when available.
- **Validation Requirements:** Checkpoint Z. Record build, data integrity, permission, platform and performance outcomes.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits a known matrix and evidence-driven validation.

**Chat Rationale:** An independent chat can validate the integrated JAR without inheriting implementation assumptions.

**Testing Prompt — Start a fresh Codex chat**

```text
Independently validate completed InventoryNexus changes in the current repository. First verify the outgoing custody and startup guards, queued authorization, canonical owner inventory editor and presence-aware view, bounded bulk outcomes, safe group activation, truthful item grants, history delivery controls, database CI and repository cleanup are present. Check the recorded MariaDB working set and history query measurements and any evidence-backed decisions to retain the current design. Confirm the source checkout is the JAR build input. Run Gradle build with JDK 21 in default mode and again with a disposable MariaDB service so both database test suites execute. Run static checks of affected permission declarations, HK2/locale resources, migration docs and JAR contents.

Use disposable Paper and copied or synthetic player data. Check standalone JSON and MariaDB plus optional Multiverse, normal world/game-mode/portal travel, canceled switches, cursor/armor/offhand/ender chest, join/quit/death/respawn, last location, outage or failed persistence, pending journal replay and restart. Verify admin confirmation, editor lifecycle and offline persistence, bulk counts, correct give quantities, valid and rejected group reloads, one failed save during a multi-player shutdown and read-only history browsing, snapshot comparison and cutoff retention. Include Java and, when available, Geyser/Floodgate Bedrock UI checks. Check storage start and history/admin workloads against the figures collected on disposable MariaDB. Record exact environment, pass/fail and any blocked or unavailable platform matrix rows. Keep this a validation task with no unrelated review or implementation.

Execute only this task. Inspect the named entry points and verify prerequisites in the current checkout. Reuse relevant prior context after checking it still applies. Default to one agent and keep investigation and validation scoped to this work.

Finish in about 150–250 words or fewer using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, say what was verified, what remains unverified and what it means for the reviewer. Distinguish measured results from expected benefits and state any changed admin/player behavior, migration, restart or other manual requirement.
Changed Files & Improvements — One concise technical line per changed file or related group. If no files changed, say so and identify the checked artifacts.
Reviewer Checks — Give 1–3 targeted checks where meaningful, with setup, action and expected behavior or the most relevant test or diagnostic. Identify checks performed and checks still needed.
Validation — Mark relevant tests and builds PASS, FAIL or NOT RUN, with meaningful failures, skips and verification gaps.
Skipped, Failed, or Deviated — Explain exceptions or partial work and omit this heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

## 8. Testing & Validation Checkpoints

| Checkpoint and timing | Patches and setup | Steps and expected results | Stop condition |
|---|---|---|---|
| A · Before dependent custody work | PATCH-01. Existing MockBukkit suites, disposable Paper with JSON and MariaDB, unique source and destination inventories. | Unit and integration tests cover normal world/mode changes, veto, missing row, interrupted writes, full journal, optional location failures, multi-player shutdown, quit and restart. Manually verify coherent mode and owner state with enforced Multiverse mode. A failed source save retains a recoverable source inventory and leaves the current owner accurate. | Item divergence, destination owner assigned to source items, unrecoverable outgoing state or admission while known storage is unavailable. |
| B · Before using the new confirmation path | PATCH-02. Existing command fixtures and scoped administrator roles. | Unit-check current authorization and expiry/single-consumption behavior. Verify authorized admin confirmation, queued-action feedback and unchanged locale loading. | Missing origin authorization check or any retired locale key still used. |
| T · Review CI before relying on DB test results | TEST-01. Disposable DB job plus ordinary build, Gradle JDK 21. | Check YAML, runner readiness, clean schema handling and test counts for default vs enabled runs. Both SQL classes run with zero environment skips. | An absent DB looks like a passing SQL job, or ordinary build/artifact breaks. |
| C · After editor, before combined admin validation | PATCH-04. MockBukkit plus Paper on both stores with two distinct modes and group profiles. | Unit-check actual stored mode selection and deduplicated reads. Verify no-op close, intended edits, concurrent activity and recoverable rejection, equipment restrictions and offline restart. Use a Java client for transfer custody and visible feedback. | Wrong mode or owner, changed items lost/duplicated, rejected edits unreported, or offline edit disappears on restart. |
| D · After bulk changes and C | PATCH-06. Disposable SQL dataset above queue capacity and active players in distinct groups. | Run a batch mixing valid records and injected failures. Change active owner during work and compare summary to committed outcomes after restart. | Stale live refresh, unbounded submission, unreported partial work or mismatched counts. |
| E · After group work and before owner-aware administration | PATCH-03. Current and legacy YAML, an unloaded world, two populated profiles and both backends. | Reject malformed candidates with active rules intact. Apply benign live changes. Verify an owner-changing reload and group command preserve both profiles through quit/restart with actionable feedback. Check legacy group migration. | Any profile is overwritten or a rejected candidate replaces effective state. |
| F · Before any history query optimization and after authorized delivery changes | PATCH-07. Existing GUI/SQL suites, disposable history data sized at two representative player/snapshot scales. | Measure first and deep page p50/p95, statement/queue latency under captures, rows examined and pruning progress. Verify authorized menu/console output, fresh viewer session, filters/layout navigation, renamed players, tie ordering and retained cutoff anchors. | Access checks missing at delivery, non-equivalent data/results, capture starvation or latency exceeding the documented staging budget. |
| G · Before and after any player-name storage change | PATCH-08. Existing MariaDB suite, identical sampled corpora/configuration across runs. | Record cold start elapsed, warm retained heap, journal byte and SQL row deltas for a name update, and restart/replay outcomes at both sizes. Set a budget from the staging machine's heap/startup and report the evidence behind any change. | Replay or collision safety changes, or startup/heap exceeds the staging budget without a documented outcome. |
| I · After PATCH-04 and C | PATCH-05. Existing MockBukkit fixtures, disposable Paper on both stores and distinct canonical owners. | Give to live and offline targets with full, partial and zero fit. Verify absent storage, shared ownership and session changes. Compare feedback with actual items and restart state. | Lost write, wrong owner, incorrect quantity or unreported partial result. |
| H · After cleanup | PATCH-09. Full build, current JAR and command fixture with and without an importer. | Verify retired files and keys have no references, JAR notices and HK2 services are present, architecture and migration paths resolve, and importer help matches actual providers. | A supported API, resource, integration or attribution was removed or help implies an unavailable provider. |
| Z · After all patches | TEST-02. Disposable Paper matching staging, Java and optional Bedrock clients, JSON and MariaDB, optional Multiverse. | Run the final checklist below. Record versions, build digest, SQL test counts and manual pass/fail per configuration. | Any critical data or permission regression, unverified required row or unexplained skip. |

### Final full-project regression checklist

- **Automated** Run default and SQL-enabled builds. Verify executed, failed and skipped counts, shaded JAR resources, HK2 discovery, command permissions, locale and config migrations.
- **Persistence** Verify an unchanged legacy JSON profile, a SQL import and an empty initialization. Check persistence across normal restart, denied startup on unavailable managed storage, journal replay, pre/post transition recovery and unique ownership of items.
- **Player flow** Exercise world, portal and game-mode switches, join/quit, multi-player shutdown, death/respawn and last location with separated and deliberately shared states. Verify armor, off-hand, cursor, ender chest and nested item data.
- **Administrator flow** Exercise confirmation, denied administrative actions, live and offline view/modify, no-op close, stale sessions, bounded bulk operations, full/partial/zero-fit grants, valid and failed group activation, registered importer guidance and storage diagnostics.
- **History** Verify browse, read-only preview and permissions, ties, compare with matching owners, unchanged periodic deduplication, pruning, payload integrity and retained anchors.
- **Platforms and performance** Smoke-test standalone and optional Multiverse on the chosen Paper build. Exercise a real Java client and Geyser/Floodgate when available. Record staging heap, transition tick time, SQL queue depth and history page/cleanup measurements from a repeatable configuration.

## 9. Finding-to-Patch Coverage Matrix

| Finding ID | Priority | Implementation Patch | Run Order | Validation Checkpoint |
|---|---|---|---:|---|
| P0-01 | P0 | PATCH-01 | 1 | A |
| P0-02 | P0 | PATCH-01 | 1 | A |
| P0-03 | P0 | PATCH-04 | 5 | C |
| P0-04 | P0 | PATCH-03 | 4 | E |
| P1-01 | P1 | PATCH-01 | 1 | A |
| P1-02 | P1 | PATCH-02 | 2 | B |
| P1-03 | P1 | PATCH-04 | 5 | C |
| P1-04 | P1 | PATCH-04 | 5 | C |
| P1-05 | P1 | PATCH-06 | 7 | D |
| P1-06 | P1 | PATCH-03 | 4 | E |
| P1-07 | P1 | PATCH-07 | 8 | F |
| P1-08 | P1 | PATCH-01 | 1 | A |
| P1-09 | P1 | PATCH-05 | 6 | I |
| P2-01 | P2 | PATCH-08 | 9 | G |
| P2-02 | P2 | PATCH-07 | 8 | F |
| P2-03 | P2 | PATCH-09 | 10 | H |
| P2-04 | P2 | TEST-01 | 3 | T |
| P3-01 | P3 | PATCH-02 | 2 | B |
| P3-02 | P3 | PATCH-09 | 10 | H |
| P3-03 | P3 | PATCH-09 | 10 | H |

The cleanup table in §4 assigns one owner to each confirmed removal. C03 is removed by replacing the view and editor implementation. C08 and C09 are deferred pending external-consumer or platform evidence. C10 remains in active use. P2-01 and P2-02 require measurements, with changes contingent on demonstrated need. TEST-02 verifies the integrated result and owns no production changes.
