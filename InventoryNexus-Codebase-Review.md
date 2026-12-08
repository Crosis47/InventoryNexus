# InventoryNexus Codebase Review and Implementation Plan
Reviewed 2026-12-08 against `afb1a7dba005b101afd89d9b914181694cf29115` plus the existing working-tree changes, including the new `HistoryMenu.java` and `HistoryMenuTest.kt`. The review covers the checkout in use. Source paths beginning with `commands/`, `profile/`, `history/`, `internal/`, `listeners/`, `view/` or `handleshare/` are relative to `src/main/java/org/mvplugins/multiverse/inventories/`. Kotlin tests use the same package root under `src/test/java/`.

## 1. Executive Summary
InventoryNexus has a solid standalone bootstrap, an optional Multiverse adapter, explicit storage contracts, Paper item codecs, and tests for both JSON and MariaDB. The most serious risks are where live inventories change hands: a source save can fail after the destination is applied, a veto can still advance ownership metadata, and a stale admin editor can overwrite newer inventory state. Tightening the transition contract first gives administrative writes and future recovery features a dependable ownership boundary. Retain atomic JSON replacement, MariaDB journaling and the existing history retention anchors, and use production-shaped measurements to decide whether database scaling work merits code changes.

### Review evidence and limits
- Baseline `gradlew.bat build --offline --no-daemon` with Temurin 21 passed. The suite reported 79 cases, with 67 passing and 12 skipped because MariaDB was unset. The shaded JAR was verified at `build/libs/InventoryNexus-0.1.0-SNAPSHOT.jar`.
- Repeated the build with an existing disposable loopback MariaDB 11.4.14 fixture. All 79 cases passed, with zero failures, errors or skips. This verifies the current tests and build. The newly identified event-order, fault-recovery and scale issues were assessed from source during this review.
- Coverage included plugin lifecycle, HK2/ACF discovery, config and group migration, world/game-mode transitions, share ownership and codecs, JSON and SQL storage and schemas, journal and local checkpoints, history and admin GUIs, permissions, bulk actions and importer hooks, optional integrations, metadata, locales, build/CI and existing tests and fixtures. Generated source, Gradle caches and vendored code were excluded from detailed review. A tracked generated diagnostic was identified from the Git inventory.
- Security checks followed command permissions, async responses, SQL binding, configuration and JDBC setup. Profile data queries bind values and interpolate validated table prefixes or internal query fragments. TLS verification defaults to enabled, the driver download is SHA-256 checked, and the configured password is excluded from the generic command property list and settings string. The online advisory lookup was unavailable. Transitive advisory status and external provider compatibility remain unverified.
- No new live Paper, Bedrock, crash injection, heap sizing or production-load checks were run. The relevant runtime checks are in §8. Performance findings P2-01 and P2-02 are measured investigations with conditional changes. Compatibility removal in §4 remains gated where external usage is plausible.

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
- **Dependencies** PATCH-01. **Related** P1-03, P1-04.
- **Regression risk** High — inventory custody and async events.
- **Validation** Verify unchanged close does zero writes, concurrent edit preserves unrelated values, world/mode changes preserve the active inventory, and item custody balances on conflict, failure and disconnect.
- **Owner** PATCH-03 · Checkpoint C.

### P1

#### P1-01 · Existing JSON data has a fail-open startup path
- **Affected files and symbols** MultiverseInventories.java `onEnable`, `denyLoginWhileStorageIsUnavailable`; profile/StorageRuntime.java `requiresProfileProtection`.
- **Problem** Admission protection is derived from the MariaDB marker, non-JSON mode or history; exceptions parsing configuration before that decision and JSON startup failures can disable the plugin and allow play on a previously managed server.
- **Impact** Players can join with separation inactive, making current data ambiguous before normal startup returns.
- **Recommended fix** Reuse startup admission protection for previously managed JSON data and distinguish first-install failures from active managed data. Tear down partially registered services while retaining the guard.
- **Dependencies** None. **Related** P0-01, P1-06.
- **Regression risk** Medium — startup behavior and legacy data detection.
- **Validation** Check valid new and existing servers, corrupt JSON configuration, failed group load, and failed startup after registration on disposable Paper.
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
- **Dependencies** PATCH-01. **Related** P0-03, P1-04.
- **Regression risk** High — backend effects, mode ownership and persistence timing.
- **Validation** Persist offline edits across restart on both stores; inject failures and verify completion, retry behavior and distinct-owner scope.
- **Owner** PATCH-03 · Checkpoint C.

#### P1-04 · Stored inventory views pick a synthesized Survival profile
- **Affected files and symbols** view/InventoryDataProvider.java `loadInventoryDataFromProfileStorage`, `loadMVInvPlayerProfile`, `getSharableValue`; profile/container/ProfileContainer.java `getPlayerProfileNow`; profile/CachedProfileDataSource.java `getPlayerProfile`, `findPlayerProfile`.
- **Problem** World-container lookup returns a new profile for absent data, so the non-null Survival check always wins. Ten individual share lookups repeat owner selection and blocking joins on the common pool. Several stat failures become null, which the GUI displays as absence.
- **Impact** Blank or wrong data for mode-specific profiles, repeated work and misleading missing-data feedback.
- **Recommended fix** Use presence-aware storage and canonical ownership to choose supported stored mode candidates and load once per unique owner, via composed futures. Separate verified empty, unavailable and corrupt data. Extract one shared view/edit status formatter as the callers change.
- **Dependencies** PATCH-01. **Related** P0-03, P1-03.
- **Regression risk** Medium — mixed group/world owner selection and display semantics.
- **Validation** Exercise missing data, stored Creative only, group-only data, common shares and a real read failure. Count loads by distinct profile and preserve the current live view.
- **Owner** PATCH-03 · Checkpoint C.

#### P1-05 · Bulk edits submit the entire selection at once and report before live refresh
- **Affected files and symbols** profile/bulkedit/BulkEditAction.java `execute`; profile/bulkedit/PlayerProfilesAggregator.java; commands/bulkedit/BulkEditCommand.java `runBulkEditAction`.
- **Problem** The action eagerly starts every key, which can exhaust the bounded MariaDB journal and queue. It decides which players to update before writes and completes after scheduling refresh rather than after refresh. Synchronous action errors and refresh failures are not counted consistently.
- **Impact** Large administrative changes can stop partway and leave misleading counts or stale live state.
- **Recommended fix** Submit bounded and ordered batches, keep explicit per-target outcomes, and revalidate live state when applying refresh. Show separate committed and failed results when only some changes succeed.
- **Dependencies** PATCH-01, PATCH-02. **Related** P0-03.
- **Regression risk** Medium — mixed scope selection and online refresh.
- **Validation** Run batches above the queue capacity with failures and changing active profiles. Compare completion counts with verified terminal outcomes and restart state.
- **Owner** PATCH-04 · Checkpoint D.

#### P1-06 · Invalid group configuration can replace active ownership with a partial map
- **Affected files and symbols** profile/group/YamlWorldGroupManager.java `load`, `getGroupsFromConfig`, `deserializeGroup`; MultiverseInventories.java `reloadConfig`, `loadGroups`.
- **Problem** Malformed entries are skipped while valid entries are installed and the previous map is cleared. Incorrect list types yield partially populated groups; the file is saved before group validation. Reload can then report success with changed ownership.
- **Impact** A configuration typo can silently change which inventories a world uses.
- **Recommended fix** Parse and validate a candidate mapping before publishing or writing. Keep last valid state on reload failure and guard startup for existing profiles. Preserve valid references to unloaded worlds and established conflict rules.
- **Dependencies** PATCH-01. **Related** P1-01.
- **Regression risk** Medium — configured group ownership and legacy migration.
- **Validation** Use config/group fixtures for malformed mappings, legitimate empty groups, unloaded worlds and successful legacy migration. Assert active state survives failed reload.
- **Owner** PATCH-05 · Checkpoint E.

#### P1-07 · History command results need the same permission and session checks as menus
- **Affected files and symbols** commands/HistoryCommand.java `respond`; history/HistoryMenu.java `request`, `showInventory`, `showEnderChest`.
- **Problem** The menu request callback checks current access and origin; `respond` checks only whether the sender is online. Direct preview navigation uses captured closures after the result has already been loaded.
- **Impact** Asynchronous responses or follow-up views can disclose private inventory details after access changes.
- **Recommended fix** Apply current permissions and active viewer checks at every deferred output and navigation boundary. Keep read-only item protection and console behavior. Reuse small callback logic only where the contracts match.
- **Dependencies** None. **Related** P1-02, P2-02.
- **Regression risk** Low — existing successful requests remain enabled.
- **Validation** Command and menu assertions for current access at delivery, stale callbacks, error paths, read-only navigation, and normal console output.
- **Owner** PATCH-06 · Checkpoint F.

### P2

#### P2-01 · MariaDB warm state and player-name writes need scale measurements
- **Affected files and symbols** profile/MariaDbProfileStorage.java `readState`, `writePlayerNames`; profile/MariaDbLiveStorage.java constructor, `writePlayerNames`; profile/PlayerNamesMapper.java `saveObservedNames`.
- **Problem** The active backend warms every stored payload, and a dirty name index snapshots the whole map. The journal and database rewrite the index rather than updating changed rows. Offline profile corpus size and new-player rate determine the cost.
- **Impact** Heap, startup time, disk journal work and database writes grow with the full dataset.
- **Recommended fix** Measure retained heap, startup and name-update costs. If full-index changes dominate, implement an ordered per-name edit for routine observations and keep full replacement for rebuild/import. Retain existing warm reads until evidence warrants a distinct redesign.
- **Dependencies** PATCH-01. **Related** P1-05.
- **Regression risk** Medium — identity uniqueness and old journal records.
- **Validation** Measure representative corpus before/after and check rename, collision, restart and journal replay. Record investigation outcome if costs fit staging targets.
- **Owner** PATCH-07 · Checkpoint G.

#### P2-02 · History player browsing scans and sorts a large candidate set per page
- **Affected files and symbols** profile/MariaDbInventoryHistory.java `listPlayers`, `listLayouts`, `listInLayouts`, `cleanBefore`; history/HistoryMenu.java `offset`.
- **Problem** The player query builds distinct UUIDs, retrieves the latest label per UUID, sorts by name and offsets the result. Layout queries and pruning share the history queue with writes. Actual query plans and contention are unmeasured.
- **Impact** Deep browsing and retention may delay both administrative reads and captures at scale.
- **Recommended fix** Measure first and deep pages, pruning and capture together. Change only proven hotspots, preserving latest player names, stable ordering and the retention anchor. Avoid schema or paging contract changes without a measured need.
- **Dependencies** None. **Related** P1-07.
- **Regression risk** Medium if schema/query changes are justified.
- **Validation** Disposable MariaDB EXPLAIN and latency/rows-read baseline, then equivalence tests for renames, equal timestamps, stream anchors and payload cleanup.
- **Owner** PATCH-06 · Checkpoint F.

#### P2-03 · Legacy migration help implies importers are bundled
- **Affected files and symbols** commands/MigrateCommand.java `onMigrateCommand`; dataimport/DataImportManager.java `register`; src/main/resources/plugin.yml `softdepend`; docs/permissions.md.
- **Problem** No bundled importer implementations or registration callers exist in the checkout. The external registration contract and current download/help references must be considered before altering plugin ordering.
- **Impact** Admins can mistake generic importer support for built-in support and waste a migration window.
- **Recommended fix** Describe provider registration accurately and verify help links. Retain the extension API and soft dependencies while their external ordering role is unresolved.
- **Dependencies** None. **Related** P3-02.
- **Regression risk** Low — help and documentation only.
- **Validation** Verify no-provider feedback and a registered test provider. Confirm permissions, tab completion and legitimate import workflow.
- **Owner** PATCH-05 · Checkpoint E.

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
- **Dependencies** PATCH-01, PATCH-03, PATCH-05. **Related** P2-03.
- **Regression risk** Low — documentation.
- **Validation** Check symbols and paths against implemented code and distinguish current test results from prior live runs.
- **Owner** PATCH-08 · Checkpoint H.

#### P3-03 · Unused configuration and generated files remain in the repository
- **Affected files and symbols** internal/config/handle/MemoryConfigurationHandle.java; config/mv_checks.xml; .kotlin/errors/errors-1796351367966.log; .gitignore.
- **Problem** The memory configuration builder has no in-tree consumers or registration annotations. The inherited Checkstyle config has no Gradle or CI consumer. The tracked Kotlin log is generated.
- **Impact** Extra diagnostic and build clutter, with an unused internal config abstraction to rediscover.
- **Recommended fix** Remove the memory handle after checking linkage, remove obsolete Checkstyle config and its now-orphaned suppression comments if unused, and untrack and ignore generated Kotlin diagnostics.
- **Dependencies** None. **Related** P3-02.
- **Regression risk** Low — internal files with an explicit linkage check.
- **Validation** Inspect HK2 descriptors and serialization registrations, run config/injection tests and verify the shaded artifact builds.
- **Owner** PATCH-08 · Checkpoint H.

## 3. Quick Wins
`PATCH-08` batches the inactive internal config handle, inherited build configuration and generated diagnostic under P3-03, then updates the current architecture map under P3-02. The retired queue enum and its keys belong with P3-01 in `PATCH-02`. `PATCH-03` removes the unused holder import while updating the editor. Each entry below has one patch owner.

## 4. Redundancy Removal & Code Cleanup
| ID | File and symbol | Status and rationale | Patch | Verification and benefit |
|---|---|---|---|---|
| C01 | `internal/command/queue/RunQueuedFailedReason.java`; `internal/locale/MVCorei18n.java` `QUEUECOMMAND_NOCOMMANDINQUEUE`, `QUEUECOMMAND_INVALIDOTP`, `QUEUECOMMAND_COMMANDEXECUTIONERROR`; `src/main/resources/multiverse-core_en.properties` and `multiverse-core_zh.properties` matching keys | Confirmed internal dead branch (P3-01) | PATCH-02 | Search registrations, callers and locale keys, then test confirmation and locales. Removes the old result mapping. |
| C02 | `view/ModifiableInventoryHolder.java` unused `MultiverseInventories` import | Confirmed unused (P0-03) | PATCH-03 | Compile. Removes an extra import. |
| C03 | `view/InventoryDataProvider.java` `loadMVInvPlayerProfile`, old `getSharableValue` and common-pool join chain, blanket `exceptionally` in `savePlayerInventoryData`; `commands/InventoryViewCommand.java` and `commands/InventoryModifyCommand.java` duplicate `getStatusMessage` | Confirmed after replacement (P1-03, P1-04) | PATCH-03 | Check callers and both modes of the editor/view, then run storage tests. Removes misleading fallbacks and duplicate formatting. |
| C04 | `internal/config/handle/MemoryConfigurationHandle.java` and its `Builder` | Confirmed unused in checkout (P3-03) | PATCH-08 | Check HK2 descriptors, serialization and documented external use before deletion. Removes unused internal config abstraction. |
| C05 | `config/mv_checks.xml`; obsolete Checkstyle suppression comments in `internal/locale/MVCorei18n.java` and `internal/locale/message/MessageReplacement.java` | Confirmed unbound by repository build and CI (P3-03) | PATCH-08 | Check IDE references and programmatic registrations. Remove orphaned comments with the rules. Removes misleading tooling config. |
| C06 | `.kotlin/errors/errors-1796351367966.log`; `.gitignore` | Confirmed tracked generated log (P3-03) | PATCH-08 | Check Git status and new ignore behavior. Retires generated noise. |
| C07 | `docs/architecture.md` inherited bootstrap/storage table and `docs/migration.md` active migration references | Confirmed obsolete current-facing context (P3-02) | PATCH-08 | Verify classes, runtime names and commands. Keep historical evidence. Reduces repeated exploration. |
| C08 | `src/main/resources/plugin.yml` legacy importer `softdepend`; `dataimport/DataImportManager.java` registration and `AbstractDataImporter.java` | External use unverified (P2-03) | Deferred; PATCH-05 corrects help | External providers may need registration and plugin ordering. Preserve both until an integration consumer audit establishes an unused entry. |
| C09 | `internal/utils/text/ChatTextFormatter.java` fallback, `listeners/SpawnChangeListener.java` platform adapters and `share/Sharables.java` reflective compatibility | Deferred platform-dependent code | Deferred | The checkout includes version fallbacks and indirect registration. Verify the supported server matrix before proposing deletion. |
| C10 | `build.gradle` optional dependencies, especially DiscordSRV; `libs` relocation/notice paths in `shadowJar` and `processResources` | Retained based on use | — | AdvancementDonePaperHelper imports DiscordSRV, optional hooks link other APIs and shading isolates libraries. No confirmed removable dependency from this review. |
`C01`–`C07` have explicit execution instructions and checkpoints. Leave the persistent profile keys, established deprecated file adapters, native checkpoints and history retention anchors in place. JAR notices and optional platform paths serve current compatibility or attribution requirements.

## 5. Shared Testing Infrastructure & Reusable Test Harnesses
| Existing infrastructure | Reuse and proposed change | Consumers |
|---|---|---|
| `TestWithMockBukkit.kt`, `MockBukkitTest.kt`, `mock/MVServerMock.java`, `mock/MVWorldMock.java`, `commands/AbstractCommandTest.kt` | Extend existing transition, group, command and history tests at the affected paths. Use existing YAML and playerdata fixtures. Keep any fault stub local to its suite until a second caller demonstrates a need. | PATCH-01 through PATCH-06, TEST-02 |
| `ProfileStorageContractTest.kt`, `MariaDbProfileStorageTest.kt`, `MariaDbInventoryHistoryTest.kt`, `OrderedDatabaseExecutorTest.kt`, `FilePerformanceTest.kt` | Reuse JSON/SQL contract coverage and existing loops and queue assertions. Attach a disposable DB service job in `.github/workflows/build.yml` through the existing `build.gradle` environment gate. Test readiness, execution and zero environment skips. | TEST-01, PATCH-01, PATCH-03, PATCH-04, PATCH-06, PATCH-07, TEST-02 |
| Disposable Paper and MariaDB setup | Reuse available local or staging fixtures and a disposable player-data copy for real events and restarts. Use temporary dataset generation and SQL EXPLAIN for investigation. | A, C, F, G, Z |
`TEST-01` adds CI provisioning for the existing integration tests. The other patches can use the current local test contract immediately. A second framework, per-fix server harness and permanent benchmark framework would duplicate existing coverage.

## 6. Dependency Analysis & Patch Grouping
- `PATCH-01` pairs the transition outcome with outgoing storage acceptance and startup admission. Fixing checkpoint ownership alone would still permit a failed JSON save to strand the source inventory. The first checkpoint uses current local tests without waiting for CI provisioning.
- `PATCH-03` owns the admin editor and its authoritative detail view together. The editor must operate on the same owner mapping it displays, and its tests build on the transition contract. `PATCH-04` independently owns bulk orchestration once the transition and confirmation changes are present. The common live validation can run after both land.
- `PATCH-02` owns destructive authorization and the dead queue result. `PATCH-06` owns history result authorization and query measurements. Those paths can progress on distinct files. `PATCH-05` keeps group loading and operator guidance close to the administrator configuration checkpoint.
- `PATCH-07` follows custody changes to measure the resulting journal work once. `PATCH-08` follows the code it documents. The final regression uses one staged matrix to observe interactions, with no second general review.

## 7. Preferred Implementation Run Order
| Run Order | Patch ID | Patch Title | Included Finding IDs | Prerequisites | Complexity | Regression Risk | Recommended Model | Reasoning Effort | Execution Mode |
|---:|---|---|---|---|---|---|---|---|---|
| 1 | PATCH-01 | Secure outgoing inventory and startup admission | P0-01, P0-02, P1-01 | None | High | High | GPT6.2 Sol | High | Sequential; A required before PATCH-03 |
| 2 | PATCH-02 | Revalidate queued command authorization | P1-02, P3-01 | None | Medium | Medium | GPT6.2 Sol | Medium | Can run alongside PATCH-01 |
| 3 | TEST-01 | Run the existing MariaDB suite in CI | P2-04 | None | Low | Low | GPT6.2 Sol | Low | Can run alongside PATCH-01 and PATCH-02 |
| 4 | PATCH-03 | Make inventory viewing and editing owner-aware | P0-03, P1-03, P1-04 | PATCH-01 | High | High | GPT6.2 Sol | High | Sequential; C required before bulk live validation |
| 5 | PATCH-04 | Bound bulk profile edits and report terminal outcomes | P1-05 | PATCH-01, PATCH-02 | Medium | Medium | GPT6.2 Sol | Medium | Can run alongside PATCH-03 after prerequisites; D after C |
| 6 | PATCH-05 | Validate group configuration before publishing it | P1-06, P2-03 | PATCH-01 | Medium | Medium | GPT6.2 Sol | Medium | Can run alongside PATCH-03, PATCH-04 and PATCH-06 |
| 7 | PATCH-06 | Unify history access checks and measure SQL browsing | P1-07, P2-02 | None | Medium | Medium | GPT6.2 Sol | Medium | Can run alongside PATCH-03 and PATCH-05 |
| 8 | PATCH-07 | Measure MariaDB working set and name-index writes | P2-01 | PATCH-01 | Medium | Medium | GPT6.2 Sol | Medium | Can run alongside PATCH-06; gate implementation on measurements |
| 9 | PATCH-08 | Remove remaining inactive files and update architecture references | P3-02, P3-03 | PATCH-01, PATCH-03, PATCH-05 | Low | Low | GPT6.2 Sol | Low | Sequential after listed patches |
| 10 | TEST-02 | Validate the final build on disposable Paper | — | PATCH-01 through PATCH-08; TEST-01 | Medium | Low | GPT6.2 Sol | Medium | Final manual checkpoint |
Use the model and effort shown for each fresh Codex chat. High effort is reserved for the two changes that coordinate live item custody with storage. Keep bounded command, SQL investigation and final verification at Medium. The CI provisioning task can use Low.

### 1. PATCH-01 · Secure outgoing inventory and startup admission
- **Findings** P0-01, P0-02, P1-01. **Prerequisites** None.
- **Grouping** Treat transition outcome, persistence and startup protection as one data-integrity change.
- **Scope** ShareHandler, ShareHandleListener, PlayerInventoryCheckpoints, StorageRuntime, both profile stores and narrow tests.
- **Testing infrastructure** Reuse TestWithMockBukkit, WorldChangeTest, GameModeChangeTest, ProfileStorageContractTest and the MariaDB suites.
- **Validation** Checkpoint The transition failure modes span synchronous Bukkit ownership changes and asynchronous storage acceptance. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** InventoryNexus is a Paper plugin that must continue to run standalone or with optional Multiverse-Core. Inspect the current checkout first. In handleshare/ShareHandler.handleSharing and listeners/ShareHandleListener, the JSON path replaces live data before outgoing persistence, and MariaDB can accept separate journal edits for different outgoing owners. The veto path returns an indistinguishable successful future and callers can stamp the destination owner or clear a pending join load without applying it. Optional last-location failures can abort quit persistence or escape teleport's failure handling. In MultiverseInventories.onEnable and profile/StorageRuntime.requiresProfileProtection, a config load error or ordinary JSON startup failure can leave existing managed servers admitting players with separation unavailable.

Implement an explicit internal outcome for applied, unchanged and vetoed transitions and preserve the public share event and veto contract. Only advance ownership, pending join state and native checkpoint metadata after the matching transition outcome. Make outgoing custody explicit before replacing live data. Reuse a single DatabaseState.Edit and the existing MariaDB journal for a multi-owner transition where possible. For JSON preserve atomic per-file publication and native recovery, with a clear partial-write and retry contract across files. Preserve optional location updates while ensuring their failure cannot silently suppress active inventory custody. Reuse the login guard for previously managed JSON and SQL data, retaining first-install behavior and unwinding partial initialization. Keep the optional adapter, public interfaces, native checkpoint metadata and existing file/schema formats compatible. Keep command GUIs, group parsing and history SQL outside scope.

Extend WorldChangeTest, GameModeChangeTest, ProfileStorageContractTest, PlayerInventoryCheckpointsTest and MariaDbProfileStorageTest using existing MockBukkit and disposable MariaDB support. Verify confirmed success, read/append/write failures, capacity, vetoes, quit and crash/restart preserve one authoritative active owner and recoverable outgoing values. On disposable Paper verify the post-world-change case and JSON startup guard. Run Gradle build and targeted source/config/static checks.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 2. PATCH-02 · Revalidate queued command authorization
- **Findings** P1-02, P3-01. **Prerequisites** None.
- **Grouping** Every confirmation producer can use the same execution-time decision and queue cleanup.
- **Scope** ConfirmCommand, internal/command/queue, queue producers, three queue locale strings.
- **Testing infrastructure** Reuse AbstractCommandTest, PermissionBundlesTest and LocaleTest.
- **Validation** Checkpoint The queue has one execution point and a finite set of producers to inspect. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** In InventoryNexus inspect ConfirmCommand, CommandQueueManager, CommandQueuePayload and every addToQueue producer under commands/ before modifying. Origin commands have scoped permissions while queue execution currently checks sender and confirmation code alone. Bind the originating authorization and relevant sender/session validity to the pending operation and evaluate them immediately before invoking its callback. Keep timeout, same-sender scoping, replacement, single consumption, existing command permissions and success behavior. Use the existing command fixture to assert execution invokes current authorization for all producers and confirm authorized, expired and replaced action behavior.

Remove internal/command/queue/RunQueuedFailedReason.java and its three unused MVCorei18n keys and English/Chinese multiverse-core properties entries after checking repo references, aliases and service descriptors. Keep other locale keys. Run targeted command/locale tests, build and static reference checks. Restrict changes to confirmation, its producers and those resource entries.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 3. TEST-01 · Run the existing MariaDB suite in CI
- **Findings** P2-04. **Prerequisites** None.
- **Grouping** The existing suites already use a common environment contract and need CI provisioning.
- **Scope** Build workflow and existing database-test configuration.
- **Testing infrastructure** Reuse MariaDbProfileStorageTest and MariaDbInventoryHistoryTest against a disposable service.
- **Validation** Checkpoint CI configuration and assertions can reuse the current JDBC tests. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Low

**Rationale:** InventoryNexus has MariaDbProfileStorageTest and MariaDbInventoryHistoryTest, enabled through INVENTORYNEXUS_TEST_MARIADB_PORT, _DATABASE, _USERNAME and _PASSWORD, with the full INVENTORYNEXUS_TEST_MARIADB_ prefix documented in docs/architecture.md. Verify the current build.gradle test gating and .github/workflows/build.yml. Add a separate job with a disposable health-checked MariaDB service and use the existing Gradle wrapper, JDK 21 and environment contract. Keep the fast default build/artifact job and ensure the SQL job proves both suites executed with zero environment-related skips. Keep credentials scoped to the test service. Reuse the existing integration tests and their cleanup. Run Gradle build in default and SQL-enabled modes, validate workflow YAML and report local and hosted execution status independently. Keep production code and database formats outside scope.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 4. PATCH-03 · Make inventory viewing and editing owner-aware
- **Findings** P0-03, P1-03, P1-04. **Prerequisites** PATCH-01.
- **Grouping** Reading, editing and closing a GUI must agree on the profile that owns each displayed slot.
- **Scope** InventoryDataProvider, InventoryGUIHelper, holders, view/modify commands, InventoryViewListener and narrow persistence API use.
- **Testing infrastructure** Reuse MockBukkit command/inventory fixtures, profile contract and SQL suites.
- **Validation** Checkpoint Inventory moves, conflict recovery and persisted ownership must agree across two stores. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Rationale:** InventoryNexus's view/InventoryDataProvider chooses Survival via ProfileContainer.getPlayerProfileNow, which synthesizes absent profiles. Replace that probe with presence-aware reads via ProfileDataSource.findPlayerProfile and canonical group/world and mode resolution. Resolve each unique owner once, compose futures without blocking a common-pool thread, and accurately report absent versus unavailable data. Keep live views and existing title/permission contracts. Extract the duplicate status formatting in InventoryViewCommand and InventoryModifyCommand as part of updating these consumers.

Verify the prerequisite ShareHandler/ShareHandleListener durability fix is present, with explicit transition outcomes, stable owner metadata and coordinated MariaDB journal writes. In the editor bind target UUID, original state and per-share owners so unchanged close writes nothing and an active world/mode, concurrent update or second editor cannot overwrite unrelated values. Put an explicit custody policy around item transfers, retry and conflict handling so nobody loses items or receives copies when an edit is refused or the target disconnects. Keep restricted equipment/padding slots and read-only protection. Save captured field changes by canonical owner, persist pending offline reload through modifyGlobalProfile, and make result completion include the applied action or reported deferral. Revalidate permissions and affected live ownership on the server thread at the relevant boundary. Remove the unused MultiverseInventories import in ModifiableInventoryHolder and retire the superseded synthesized probe, common-pool reads and duplicate error swallowing within this path. Preserve existing public methods or provide a compatible adapter within their current contract.

Reuse MockBukkit and the storage contract/MariaDB tests. Verify Creative-only and group-only stored data, missing versus failed reads, unchanged close, competing edits, ownership changes, item conservation in all completion paths and offline edit across a restart on both backends. Use a disposable Paper server to verify supported inventory interactions and admin feedback. Run Gradle build and static checks on changed callers, permission checks and asynchronous continuations.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 5. PATCH-04 · Bound bulk profile edits and report terminal outcomes
- **Findings** P1-05. **Prerequisites** PATCH-01, PATCH-02.
- **Grouping** Bulk scheduling and the truthful completion contract belong in one edit.
- **Scope** profile/bulkedit and commands/bulkedit/BulkEditCommand.
- **Testing infrastructure** Reuse MockBukkit commands and the bounded MariaDB/profile contract tests.
- **Validation** Checkpoint The operation has one aggregate entry point with explicit per-target outcomes. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Verify InventoryNexus already has outgoing transition protection, explicit owner tracking and execution-time authorization of queued operations. In profile/bulkedit/BulkEditAction.execute and PlayerProfilesAggregator, the entire selection starts at once and the summary arrives after live refresh is scheduled. Bound admissions so batches larger than the MariaDB queue can finish, preserve per-player order, and report terminal outcomes from storage and any relevant live refresh. Revalidate online UUID and affected active owner on the server thread before refresh, so the current state is never applied from a stale selection. Count synchronous and asynchronous failures and clarify partially committed results. Keep command permissions and scope/mode selection intact. Do not change the GUI editor, confirmations or database queue limits.

Use existing MockBukkit command coverage, OrderedDatabaseExecutorTest and the disposable database suites. Validate over-capacity selection, success and failure counts, refresh after a context change, and records after restart. Run Gradle build and inspect changed future chains for rejection and shutdown behavior.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 6. PATCH-05 · Validate group configuration before publishing it
- **Findings** P1-06, P2-03. **Prerequisites** PATCH-01.
- **Grouping** Group reload and operator guidance share the administrator configuration checkpoint.
- **Scope** YamlWorldGroupManager, bootstrap reload, MigrateCommand, help resources and migration/permission documentation.
- **Testing infrastructure** Reuse ConfigTest, WorldGroupManagerTest and existing command fixtures.
- **Validation** Checkpoint Existing parser and command boundaries bound the possible changes. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Verify InventoryNexus guards admission when startup fails on an already-managed installation. In YamlWorldGroupManager.load/getGroupsFromConfig/deserializeGroup and MultiverseInventories.reloadConfig, validate a full candidate before writing or replacing group ownership. Keep the active map and effective config after a failed reload and give the administrator the exact invalid field or group. Preserve a legitimate empty group configuration, configured unloaded worlds, existing overlap policy, optional integrations and legacy migrations. Leave maintenance of active gameplay profiles to the established transition boundary.

MigrateCommand advertises three named legacy sources, while DataImportManager has a provider registry with no bundled concrete provider. Inspect README, docs/permissions.md, docs/migration.md and help strings and make provider registration and availability explicit. Verify link destinations before retaining them. Preserve public importer registration and existing soft dependency ordering unless actual external consumer evidence establishes redundancy. Reuse ConfigTest, WorldGroupManagerTest and MockBukkit command fixtures, covering malformed config, valid legacy input, reloading with unloaded world names, no provider and a registered test provider. Run Gradle build and config/resource reference checks.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 7. PATCH-06 · Unify history access checks and measure SQL browsing
- **Findings** P1-07, P2-02. **Prerequisites** None.
- **Grouping** The same history-browser paths need safe async delivery and representative query validation.
- **Scope** HistoryCommand, HistoryMenu, MariaDbInventoryHistory and tests.
- **Testing infrastructure** Reuse HistoryMenuTest, HistoryCommandTimeTest and MariaDbInventoryHistoryTest.
- **Validation** Checkpoint Current callback boundaries and measurable SQL queries keep the work bounded. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Inspect InventoryNexus HistoryCommand.respond, HistoryMenu.request and direct preview navigation. Reuse existing viewer/origin validation where appropriate and enforce current permission and valid session for deferred command results and menu navigation. Preserve the console path and existing permission name, ordering, read-only slots and captured-owner comparison semantics. Share only equivalent callback behavior. Reuse HistoryMenuTest and existing command fixtures to verify allowed output, current access checks and stale result handling.

On disposable MariaDB, measure listPlayers, listLayouts, listInLayouts and cleanBefore with representative player/history counts. Record EXPLAIN, elapsed and rows read where available for first/deep pages and after writes/pruning. listPlayers derives distinct players and latest labels before the page is returned, and all work shares the capture queue. Constrain any SQL change to demonstrated hotspots and preserve chronological snapshot order with ID ties, latest labels, retention anchors and payload cleanup. A documented baseline and no query change are an acceptable outcome when the budget is met. Use the existing MariaDbInventoryHistoryTest and avoid a new permanent benchmark harness. Run Gradle build and changed SQL, permission and reference checks.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 8. PATCH-07 · Measure MariaDB working set and name-index writes
- **Findings** P2-01. **Prerequisites** PATCH-01.
- **Grouping** Measure the startup footprint first, then isolate a proven write amplification issue.
- **Scope** MariaDbProfileStorage, MariaDbLiveStorage, DatabaseState/DatabaseJournal, PlayerNamesMapper and storage tests.
- **Testing infrastructure** Use the existing disposable MariaDB suite and ephemeral synthetic profile data.
- **Validation** Checkpoint The measurements determine whether a narrow storage change is needed. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Verify InventoryNexus MariaDB writes use coordinated journal batches for transitions and can replay existing pending data. Inspect MariaDbProfileStorage.readState/writePlayerNames, MariaDbLiveStorage warm state, DatabaseState/DatabaseJournal and PlayerNamesMapper.saveObservedNames. With the existing disposable MariaDB test setup, generate a repeatable representative corpus, measure startup time and retained heap, and record name-update journal bytes, SQL rows written and latency at two corpus sizes. Ordinary name observations currently snapshot and replace the whole index. If measured write amplification warrants work, use a per-name ordered edit for ordinary changes while retaining full replacement for rebuild/import; preserve identity, collision checks, rename ordering and compatibility with previous journal entries. Record warm working-set limits for staging and leave an unproven warm-cache or backend redesign out of scope. Reuse the JDBC storage and player-name tests. Verify restart, old replay, rename/collision invariants and before/after counts. Run Gradle build and storage/static checks.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 9. PATCH-08 · Remove remaining inactive files and update architecture references
- **Findings** P3-02, P3-03. **Prerequisites** PATCH-01, PATCH-03, PATCH-05.
- **Grouping** Batch independent low-risk cleanup with the current map of affected code.
- **Scope** Internal memory config handle, inherited Checkstyle config, generated log and architecture/migration notes.
- **Testing infrastructure** Reuse ConfigTest, InjectionTest, LocaleTest and the shaded build.
- **Validation** Checkpoint Removal and current-path documentation can be checked with local searches and the existing build. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Low

**Rationale:** Inspect InventoryNexus's current classes and verify prerequisites: transition custody and JSON startup admission are explicit, inventory editing uses canonical owners, and group reload validates before activating. Confirm internal/config/handle/MemoryConfigurationHandle.java has no project, HK2, serialization, or documented external uses and remove it if those checks hold. Verify config/mv_checks.xml has no active Gradle, IDE or CI consumers, then remove it and any orphaned suppression comments in internal/locale/MVCorei18n.java and internal/locale/message/MessageReplacement.java after checking actual use. Remove the tracked .kotlin/errors/errors-1796351367966.log and add an ignore rule for Kotlin diagnostics. Keep licenses and dependency notices and avoid unrelated formatting. Refresh docs/architecture.md and docs/migration.md to lead with the current standalone and optional Multiverse architecture, storage acceptance and restart requirements. Preserve historical baseline and validation evidence with dated labels. Verify paths and class names, run ConfigTest, InjectionTest, LocaleTest, Gradle build and static reference checks.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

### 10. TEST-02 · Validate the final build on disposable Paper
- **Findings** —. **Prerequisites** PATCH-01 through PATCH-08; TEST-01.
- **Grouping** Run the combined regression once with all changes installed.
- **Scope** Existing test suites, shaded JAR and disposable servers.
- **Testing infrastructure** Reuse MockBukkit, database suites and existing Paper/Java client fixtures when available.
- **Validation** Checkpoint The task integrates known scenarios without further architecture or code review. in §8.
**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Rationale:** Validate completed InventoryNexus changes in the current repository. First verify the outgoing custody and startup guards, queued authorization, canonical owner inventory editor and presence-aware view, bounded bulk outcomes, candidate group reload, history delivery controls and CI database coverage are present. Confirm the source checkout is the JAR build input. Run Gradle build with JDK 21 in default mode and again with a disposable MariaDB service so both database test suites execute. Run static checks of affected permission declarations, HK2/locale resources, migration docs and JAR contents.

Use disposable Paper and copied or synthetic player data. Check standalone JSON and MariaDB plus optional Multiverse, normal world/game-mode/portal travel, canceled switches, cursor/armor/offhand/ender chest, join/quit/death/respawn, last location, outage or failed persistence, pending journal replay and restart. Verify admin confirmation, editor lifecycle and offline persistence, bulk counts, corrupt group reload behavior and read-only history browsing, snapshot comparison and cutoff retention. Include Java and, when available, Geyser/Floodgate Bedrock UI checks. Check storage start and history/admin workloads against the figures collected on disposable MariaDB. Record exact environment, pass/fail and any blocked or unavailable platform matrix rows. Keep this a validation task with no unrelated review or implementation.
```text
undefined

Work in a single Codex chat with one agent by default. Inspect the named entry points and verify prerequisite behavior in the checkout before changing code. Preserve unrelated behavior and existing integrations. Document meaningful verification gaps.

Finish with a concise summary of roughly 100–200 words or fewer for routine work. Use these headings:

**Changed Files & Improvements**
- One line per changed file or related group, with its actual change. For validation-only work summarize the artifacts checked.

**Validation**
- Tests/build: PASS, FAIL, or NOT RUN, with relevant failure details.

**Skipped, Failed, or Deviated**
- State skipped, partial, failed or materially different work and why. Omit this heading when there were no exceptions. Keep diffs, source excerpts and full logs out of the summary.
```

## 8. Testing & Validation Checkpoints
| Checkpoint and timing | Patches and setup | Steps and expected results | Stop condition |
|---|---|---|---|
| A · Before dependent custody work | PATCH-01. Existing MockBukkit suites, disposable Paper with JSON and MariaDB, unique source and destination inventories. | Unit and integration tests cover normal world/mode changes, veto, missing row, interrupted writes, full journal, optional location failures, quit and restart. Manually verify coherent mode and owner state with enforced Multiverse mode. A failed source save retains a recoverable source inventory and leaves the current owner accurate. | Item divergence, destination owner assigned to source items, unrecoverable outgoing state or admission while known storage is unavailable. |
| B · Before using the new confirmation path | PATCH-02. Existing command fixtures and scoped administrator roles. | Unit-check current authorization and expiry/single-consumption behavior. Verify authorized admin confirmation, queued-action feedback and unchanged locale loading. | Missing origin authorization check or any retired locale key still used. |
| T · Review CI before relying on DB test results | TEST-01. Disposable DB job plus ordinary build, Gradle JDK 21. | Check YAML, runner readiness, clean schema handling and test counts for default vs enabled runs. Both SQL classes run with zero environment skips. | An absent DB looks like a passing SQL job, or ordinary build/artifact breaks. |
| C · After editor, before combined admin validation | PATCH-03. MockBukkit plus Paper on both stores with two distinct modes and group profiles. | Unit-check actual stored mode selection and deduplicated reads. Verify no-op close, intended edits, concurrent activity and recoverable rejection, equipment restrictions and offline restart. Use a Java client for transfer custody and visible feedback. | Wrong mode or owner, changed items lost/duplicated, rejected edits unreported, or offline edit disappears on restart. |
| D · After bulk changes and C | PATCH-04. Disposable SQL dataset above queue capacity and active players in distinct groups. | Run a batch mixing valid records and injected failures. Change active owner during work and compare summary to committed outcomes after restart. | Stale live refresh, unbounded submission, unreported partial work or mismatched counts. |
| E · After group work | PATCH-05. Current and legacy group YAML plus an unloaded world, admin commands and a test provider. | Verify graceful rejection of malformed candidate, unchanged active state, first load, migration and restart, successful valid reload, group behavior and useful importer feedback. | A failed load rewrites input or replaces a valid ownership map, or an external registration contract regresses. |
| F · Before any history query optimization and after authorized delivery changes | PATCH-06. Existing GUI/SQL suites, disposable history data sized at two representative player/snapshot scales. | Measure first and deep page p50/p95, statement/queue latency under captures, rows examined and pruning progress. Verify authorized menu/console output, fresh viewer session, filters/layout navigation, renamed players, tie ordering and retained cutoff anchors. | Access checks missing at delivery, non-equivalent data/results, capture starvation or latency exceeding the documented staging budget. |
| G · Before and after any player-name storage change | PATCH-07. Existing MariaDB suite, identical sampled corpora/configuration across runs. | Record cold start elapsed, warm retained heap, journal byte and SQL row deltas for a name update, and restart/replay outcomes at both sizes. Set a budget from the staging machine's heap/startup and report the evidence behind any change. | Replay or collision safety changes, or startup/heap exceeds the staging budget without a documented outcome. |
| H · After cleanup | PATCH-08. Full build and current JAR manifest/resources. | Verify retired files/keys have no references, JAR notices and expected HK2 services are present, and architecture/migration paths resolve. | A supported API, resource, integration or attribution was removed. |
| Z · After all patches | TEST-02. Disposable Paper matching staging, Java and optional Bedrock clients, JSON and MariaDB, optional Multiverse. | Run the final checklist below. Record versions, build digest, SQL test counts and manual pass/fail per configuration. | Any critical data or permission regression, unverified required row or unexplained skip. |

### Final full-project regression checklist
- **Automated** Run default and SQL-enabled builds. Verify executed, failed and skipped counts, shaded JAR resources, HK2 discovery, command permissions, locale and config migrations.
- **Persistence** Verify an unchanged legacy JSON profile, a SQL import and an empty initialization. Check persistence across normal restart, denied startup on unavailable managed storage, journal replay, pre/post transition recovery and unique ownership of items.
- **Player flow** Exercise world, portal and game-mode switches, join/quit, death/respawn and last location with separated and deliberately shared states. Verify armor, off-hand, cursor, ender chest and nested item data.
- **Administrator flow** Exercise confirmation, denied administrative actions, live and offline view/modify, no-op close, stale sessions, bounded bulk operations, failed group reload, registered importer guidance and storage diagnostics.
- **History** Verify browse, read-only preview and permissions, ties, compare with matching owners, unchanged periodic deduplication, pruning, payload integrity and retained anchors.
- **Platforms and performance** Smoke-test standalone and optional Multiverse on the chosen Paper build. Exercise a real Java client and Geyser/Floodgate when available. Record staging heap, transition tick time, SQL queue depth and history page/cleanup measurements from a repeatable configuration.

## 9. Finding-to-Patch Coverage Matrix
| Finding ID | Priority | Implementation Patch | Run Order | Validation Checkpoint |
|---|---|---|---:|---|
| P0-01 | P0 | PATCH-01 | 1 | A |
| P0-02 | P0 | PATCH-01 | 1 | A |
| P0-03 | P0 | PATCH-03 | 4 | C |
| P1-01 | P1 | PATCH-01 | 1 | A |
| P1-02 | P1 | PATCH-02 | 2 | B |
| P1-03 | P1 | PATCH-03 | 4 | C |
| P1-04 | P1 | PATCH-03 | 4 | C |
| P1-05 | P1 | PATCH-04 | 5 | D |
| P1-06 | P1 | PATCH-05 | 6 | E |
| P1-07 | P1 | PATCH-06 | 7 | F |
| P2-01 | P2 | PATCH-07 | 8 | G |
| P2-02 | P2 | PATCH-06 | 7 | F |
| P2-03 | P2 | PATCH-05 | 6 | E |
| P2-04 | P2 | TEST-01 | 3 | T |
| P3-01 | P3 | PATCH-02 | 2 | B |
| P3-02 | P3 | PATCH-08 | 9 | H |
| P3-03 | P3 | PATCH-08 | 9 | H |
Cleanup coverage is in §4 (`C01`–`C07`). `C03` is removed by the corrected editor/reader implementation. `C08`–`C10` remain justified or deferred. `TEST-02` verifies completed changes and owns no duplicate implementation. The patch dependency graph is acyclic and each actionable finding has one implementation owner.

