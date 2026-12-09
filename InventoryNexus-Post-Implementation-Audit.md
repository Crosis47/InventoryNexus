# InventoryNexus Post-Implementation Audit

Audited December 8, 2026 · `main` at `3e974555e18cc732e77b9fea93e97e7ec7ecf6cb`.

## 1. Executive Summary & Current Readiness

**Not ready — corrective work required.** The implementation secures outgoing profile data before replacing carried inventory, preserves the source owner on veto, validates group policy before activation, and checks current permission before executing queued commands or delivering deferred history results. The editor now conserves items by using a detached draft, but the replacement removed transfers between the editor and target inventories. Global-profile bulk modification still submits the full selection at once, and an interrupted seasonal reset can publish an archive of an already-cleared database. Of 20 original findings, **15 are verified resolved, 2 are implemented with validation pending, and 3 are partially resolved**. The audit records **3 P1 and 2 P2 findings** (one regression, one new patch-induced defect, one unresolved original finding and two validation gaps), with the remaining release evidence concentrated in reset recovery, reproducible history latency and a corrected-artifact Paper run.

## 2. Audit Scope & Evidence

- **Original review** [InventoryNexus-Codebase-Review.md](InventoryNexus-Codebase-Review.md), §2, §4, §7–9. The matching revision was introduced by `8e137d1a3c9ae5e68cf95cf4ecf406f9106c7eeb` and is unchanged through the target (blob `a178398b9457341d49863201e43bc3f5a78eb5df`). Its opening line identifies `a76b667461f2176197b1fd99e2639f201f94b2ee` as the reviewed source. Git confirms that it is the first implementation commit's direct parent. The earlier report blob was superseded by the matching review.
- **Target** Initial `git status --porcelain=v1 --untracked-files=all` was empty. No staged, unstaged or untracked inputs were present. The local `origin/main` tracking ref matched HEAD. No remote fetch, checkout, commit, or deployment was part of the audit.
- **Cumulative change set** `git diff --name-status a76b6674 HEAD`, `git diff --stat a76b6674 HEAD` and path-scoped old/new comparisons. Net change was 124 files, 7,235 insertions and 2,552 deletions. The window adds journal/slot-edit and saved-owner logic, SQL backup/schema maintenance, tests and history timing documentation. It deletes the queue result enum and locale entries, an internal config handle, inherited Checkstyle rules, root group example, tracked Kotlin diagnostic and empty test shell. Build dependencies and the wrapper are unchanged. Packaging impact comes from new code/resources and the dual CI jobs.
- **Claims and attribution** `8e137d1a` describes transition custody; `3545d45a` describes durable JSON publication and command reauthorization; `8efb34fc` adds the SQL CI job; `14b8fba9` groups policy, editor, give and bulk changes; `3e974555` adds recovery/reset plus history delivery, incremental names and operator guidance. These commits support attribution. They do not establish a one-to-one task execution log. The report below distinguishes shipped code and recorded results from verified acceptance.
- **Impacted callers** Paper world/mode/portal, join/quit, death, native player data and disable events feed the profile handlers and both storage providers. Group settings, administrative edits/give/bulk, optional Multiverse destination handling, and history use the same stored or carried ownership rules. Schema upgrade/reset interacts with the writer lease, old journals, installation markers and native saves. Comparison stayed within those paths and their call sites, test/build contracts and documented compatibility boundaries.
- **Supporting runtime evidence** The local evidence folder `%USERPROFILE%\.cache\inventorynexus-independent-3e974555\` contains `validation.md`, JUnit XML, Paper probe logs and raw history timings and EXPLAIN output. It records same-source disposable Paper 26.3 build 227 on Java 25, SQL 11.4.14, synthetic Java protocol clients, Multiverse-Core 5.8.2 and Geyser/Floodgate startup. The archived JAR digest is `4b6a3c89d8938cbb8374a5a2da89f6cad5eb3c97e066fd831540116e672100af`. This audit rebuilt the target separately and treats the archived checks as prior same-revision evidence. No new Paper or signed-in Bedrock run, live or production data, hosted CI run, production load, external importer binary, or fresh transitive dependency advisory review was in scope.

### Checks performed in this audit

| Check | Result | Scope and limitations |
|---|---|---|
| Git target, baseline, original report blob, net diff, `git diff --check a76b6674 HEAD` | PASS | Baseline and report revision independently corroborated. Diff whitespace check returned no issues. |
| `gradlew.bat build --offline --no-daemon --rerun-tasks`, then `build --offline --no-daemon` to capture the default XML | PASS | Windows, Temurin 21.0.12.1+1, Gradle 8.10.2, cached offline distribution and dependencies. Eight tasks executed on forced build. 133 discovered, 110 passed, 23 skipped (22 gated JDBC cases, one opt-in measurement), zero failures. Existing compiler deprecations remain. |
| `gradlew.bat build --offline --no-daemon` with `INVENTORYNEXUS_TEST_MARIADB_{PORT,DATABASE,USERNAME,PASSWORD}` | PASS | New synthetic loopback MariaDB 11.4.14 database and database-scoped test account. 133 discovered, 132 passed, one opt-in skip, zero failures. Profile SQL 17/17 and history SQL 5/5. The root-only missing-ALTER subcase did not run in this account configuration. |
| `gradlew.bat test --offline --no-daemon --tests '*MariaDbWarmStateMeasurementTest'` with the same SQL fixture and `INVENTORYNEXUS_MEASURE_STORAGE=1` | PASS | One test, zero skips/failures. Startup 22.1 and 178.0 ms for 500 and 5,000 players (3,000 and 30,000 profiles), with 10.13 and 92.42 MiB post-GC retained deltas. The ordinary rename added 74 journal bytes and affected one SQL row at both sizes. |
| Shaded JAR contents, retired references and ignore rule | PASS | Independently inspected `plugin.yml`, HK2 descriptor, `HistoryMenu`, English/Chinese bundles, license and dependency notices. Retired code/config names absent in source/build/CI, Kotlin diagnostic matches the ignore rule. Rebuilt JAR SHA-256 `a04b319f5d0d20e5c094e1e67b852d2927e75753a709f892654822cf158d2b8c`. |
| `gh run list --repo Crosis47/InventoryNexus --commit 3e974555e18cc732e77b9fea93e97e7ec7ecf6cb` | BLOCKED | GitHub's Actions endpoint returned HTTP 404 in this session. No hosted result inferred. |
| Paper defect reproducers, crash between SQL reset and marker publication, production history budget | NOT RUN | Archived runtime and SQL measurements used where attributable. A targeted corrected-artifact checkpoint is specified below. |

The first wrapper attempt failed to create its lock under the nonexistent default Gradle home. The first SQL attempt overlapped the finishing default build and failed on the Windows test-report lock. Both are infrastructure results. Subsequent checks used the checkout's ignored Gradle cache and sequential execution.

## 3. Original Finding & Patch Verification

Source abbreviations here use `src/main/java/org/mvplugins/multiverse/inventories/` as the production root and the corresponding `src/test/java/` package as the test root.

| Original Finding | Original Patch | Verification Status | Evidence / Remaining Gap | Audit Finding ID |
|---|---|---|---|---|
| P0-01 · Outgoing custody | PATCH-01 | Implemented — validation pending | `ShareHandler.transfer` requires recoverable acceptance before apply, storage groups outgoing changes and location is independent. Portal, outage, interrupted publication and replay have prior disposable evidence. Exact final slow-read/full-journal handoff and corrected-artifact failure matrix remain open. | P2-02 |
| P0-02 · Veto ownership | PATCH-01 | Verified resolved | Explicit applied/unchanged/vetoed result. `ShareHandleListener` retains source and pending join load. World/mode veto and pending join tests plus prior native portal retry. | — |
| P0-03 · Stale editor | PATCH-04 | Partially resolved | Session and canonical owners bound to a detached draft. Slot compare-and-set and no-op close protect current data. External stack transfers are gone, and tests exercise the narrower workflow. | P1-02 |
| P0-04 · Live group cutover | PATCH-03 | Verified resolved | `YamlWorldGroupManager.validateOwners` checks active, transitioning and departing owners. Detached group edits publish only after validation and persistence. Current fixtures and prior both-store group/restart checks cover rejection and benign edits. | — |
| P1-01 · JSON admission | PATCH-01 | Verified resolved | `StorageRuntime.requiresProfileProtection` checks existing managed data before parse; failed managed startup tears down partial services and registers an admission guard. Prior Paper malformed configuration/name-index and fresh setup evidence corroborate. | — |
| P1-02 · Queued authorization | PATCH-02 | Verified resolved | `CommandQueueManager.confirm` rechecks originating permission and sender/session, consumes once and expires. `QueuedCommandTest` covers producer permissions, replacement, quit and expiry. | — |
| P1-03 · Editor persistence | PATCH-04 | Verified resolved | `InventoryDataProvider.commitChanges` groups canonical edits and durable reload markers. Current storage fixtures and archived both-store offline restart, failure/conflict and live feedback cover the supported draft changes. | — |
| P1-04 · Stored view mode | PATCH-04 | Verified resolved | Presence-aware reads, per-owner composition and shared output routing. `InventoryEditorTest` covers Creative/group storage and no-data; checked provider error propagation and unchanged live route. | — |
| P1-05 · Bulk outcomes | PATCH-06 | Partially resolved | Shared runner bounds profile operations and distinguishes storage and refresh outcomes. SQL over-capacity tests and seeded Paper runs cover that path. A separate global modify caller eagerly starts the full selection and lacks terminal storage-failure accounting. | P1-03 |
| P1-06 · Invalid group config | PATCH-03 | Verified resolved | Candidate parse, owner validation before publish, legacy/unloaded world and empty-group tests. Prior failed and harmless reloads on both backends. | — |
| P1-07 · History delivery | PATCH-07 | Verified resolved | Current permission and player-object check before callback output. Deferred-revocation, replacement-session and authorized console fixtures, with menu origin checks retained. | — |
| P1-08 · Shutdown isolation | PATCH-01 | Verified resolved | Disable handles synchronous and asynchronous errors per player and drains accepted writes. Current checkpoint tests and prior three-player Paper probes verify the remaining two saves after one failure. | — |
| P1-09 · Accurate grants | PATCH-05 | Verified resolved | Shared canonical live/stored targeting, fit-based quantity and terminal result. Give tests plus prior Paper 2/5 live, 0/5 full and 4/5 stored, including restart. | — |
| P2-01 · SQL warm state and name writes | PATCH-08 | Verified resolved | Incremental ordered name entries for ordinary changes, full replacement for rebuild/import and old replay compatibility. Two-size measurement and replay evidence. Remote load and peak heap are staging limits rather than established defects. | — |
| P2-02 · History browse cost | PATCH-07 | Partially resolved | The tracked measurement covers one corpus over three phases, with query invariants checked. Same-sized independent new databases picked a worse plan and the queued page exceeded the documented local reference twice. A second corpus size and production load remain unmeasured. | P2-01 |
| P2-03 · Importer guidance | PATCH-09 | Verified resolved | `MigrateCommand`, migration/permission guidance and fixture with and without a registered provider distinguish an available importer from the extension mechanism. Real external binaries remain outside verified compatibility. | — |
| P2-04 · SQL CI | TEST-01 | Implemented — validation pending | Workflow provisions a database and checks both XML suites for no skips. Local default/DB runs have separate counts. A hosted run on the release SHA was not verified in this audit. | P2-02 |
| P3-01 · Dead queue result | PATCH-02 | Verified resolved | Enum, locale mappings and matching entries removed. Command tests still run. | — |
| P3-02 · Current architecture | PATCH-09 | Verified resolved | Current custody, migration and standalone bootstrap precede distinctly labeled historical material. Guidance names real paths and operational boundaries. | — |
| P3-03 · Inactive files | PATCH-09 | Verified resolved | Internal handle, Checkstyle config/comments, root sample, tracked log and empty test removed. JAR still has HK2, locale and notices. | — |

### Original task and cleanup status

| Original Task | Evidence of implementation or reported completion | Independent verification and remaining checkpoint |
|---|---|---|
| PATCH-01 · Custody/admission | `8e137d1a`, `3545d45a`; prior Paper portal, outage, restart, shutdown artifacts | Core code and fixtures present. A remains open for focused failure timing and final artifact evidence. |
| PATCH-02 · Queue | `3545d45a`; removed legacy queue symbols | B verified by current command suite and static locale references. |
| TEST-01 · SQL CI | `8efb34fc`; two workflow jobs, service and XML assertion | T locally checked. Hosted status remains pending. |
| PATCH-03 · Group rules | `14b8fba9`; validation and migration fixtures | E verified in current code/tests and prior both-store restart probes. |
| PATCH-04 · View/editor | `14b8fba9`; owner-aware editor and reads, prior item move/restart evidence | C verifies the move-only model. Baseline editor transfers require correction. |
| PATCH-05 · Give | `14b8fba9`; fits and backend result work | I checked in tests and prior Paper, with final interacting smoke in Q4. |
| PATCH-06 · Bulk | `14b8fba9`; publication-waiting runner, terminal outcome tests | D verified for the shared runner, incomplete at global modify entry point. |
| PATCH-07 · History | `3e974555`; authorization and committed timing report | F access/correctness verified. Latency result could not be reproduced within reference under the alternate plan. |
| PATCH-08 · Warm state | `3e974555`; incremental changes and measured fixture | G met at sampled local sizes. Preserve prior format and full rebuild path. |
| PATCH-09 · Cleanup/docs | `14b8fba9`, `3e974555`; operator/help changes and cleanup deletions | H source, tests and packaged artifact checked. External provider compatibility was intentionally deferred. |
| TEST-02 · Final Paper matrix | Same-target local records describe both stores, current artifacts, simulated Java flows and optional startup | Z partially evidenced. No signed-in Bedrock acceptance or full current workflow execution verified. Archive did not exercise reset interruption at SQL commit and marker publication. Q4 supersedes unchecked rows in the corrective scope. |

Original: C01–C07 and C11–C13 were reconciled via the diff, references, shared command/status paths, rebuilt JAR and relevant tests. Original: C08 (provider API and load order) and C09 (platform/reflective adapters) remain deliberate compatibility deferrals. Original: C10 remains used by optional hooks, relocation and dependency notices. The embedded MockBukkit, JDBC contracts and Paper probes cover the planned shared infrastructure. No new permanent harness or removal of supported compatibility code is warranted.

## 4. Prioritized Audit Findings

| Priority | Definition |
|---|---|
| P0 | Critical security, severe data corruption/loss or production-failure risks. |
| P1 | Material correctness, reliability, compatibility, performance or usability problems under realistic conditions. |
| P2 | Meaningful patch-induced debt, localized design problems or cleanup issues with concrete maintenance or reliability costs. |
| P3 | Minor patch-related polish, consistency or low-risk cleanup. |

### P1-01 · Reset retry can archive an already-cleared season

**Origin** New patch-induced defect. **Evidence** Confirmed by control flow; crash injection pending.

`profile/StorageRuntime.java:159` runs `resetInstallation` on every startup with a pending request, writes the new generation marker only after the SQL reset returns, and then removes the request. `profile/MariaDbProfileStorage.java:110` exports the backup and separately commits the deletes. `profile/MariaDbBackup.java:39` gives each export a fresh random name. A failure after committed deletion and before request removal causes startup to back up the already-empty scoped tables. A failure after marker publication also selects the new journal for the second archive. A successful original backup remains available. The unexpected newer archive can be mistaken for the previous season and requires manual identification during restore. The reset first appears in `3e974555`; it interacts with Original: PATCH-01 journal recovery and is outside the original findings matrix.

Bind the validated pre-reset archive and recovery state to the request UUID. A retry should resume finalization and lead operators to the same archive, with the proper old journal and native generation. Preserve the existing startup admission gate, scoped transactional deletion and writer lease. Q1 must verify both interruption boundaries and restore the actual pre-reset contents. Assigned **PATCH-01**.

### P1-02 · Inventory editor no longer transfers items to or from a player

**Origin** Regression. **Evidence** Confirmed by old/new input paths and the narrowed current test.

At `a76b6674`, `listeners/InventoryViewListener.java` allowed normal storage-slot clicks and transfers with the administrator's cursor and bottom inventory, and applied separate restrictions to equipment and padding. At `14b8fba9`, `onInventoryClick` cancels all editor actions, routes only left clicks with an empty cursor, and `view/ModifiableInventoryHolder.java:53` accepts slots 0–40 in the top inventory only. `view/InventoryCommands.java` explicitly advertises two target slots for a move or swap. `InventoryEditorTest` confirms real cursors stay outside the draft. The safety restriction is explicit in implementation, but no scope change approving loss of the add/remove workflow was found. Original: P0-03 and PATCH-04 require custody for GUI transfers and preservation of caller contracts. Give covers some additions and has no equivalent withdrawal path.

Keep the detached draft and optimistic owner/session validation. Restore a bounded, explicit deposit and withdrawal workflow with one recoverable custody outcome for each transfer; the patch may choose safe controls independently of the old click gestures. Validate conservation for live, stored, rejected and interrupted paths, plus current internal moves. No change should commit a transfer if either endpoint lacks a safe settlement path. Assigned **PATCH-02**, Q2.

### P1-03 · Global-profile bulk modification bypasses bounded execution

**Origin** Unresolved original finding. **Evidence** Confirmed by baseline and target source.

`commands/bulkedit/globalprofile/ModifyCommand.java:59` still maps every supplied key into an immediately submitted `modifyGlobalProfile` future. The property callback increments a counter before the write outcome, and `allOf(...).thenRun(...)` loses the entire summary when any write fails. The only baseline-to-target diff at this entry point adds the originating permission check. `profile/bulkedit/BulkEditAction.java` and `BulkEditRunner.java` bound the other paths, so their over-capacity test and PASS results omit this command. Original: P1-05/PATCH-06 and D cover bounded profile edits. A large selection or one failed publish can produce a partial metadata change without a reliable terminal summary. This exposure predates the implementation.

Reuse serialized, terminal execution for this property command. Preserve its syntax, property validation, confirmation permission, and the fact that modifying global login metadata does not itself refresh an online inventory. Q3 checks a command-level over-capacity selection, mixed per-target failure, resulting metadata after restart, and accurate final counts. Assigned **PATCH-03**.

### P2-01 · History player pages are sensitive to MariaDB's selected index

**Origin** Validation gap / suspected issue. **Evidence** Observed reference miss on two previously recorded disposable databases at the audited SHA. No before/after product regression established.

`profile/MariaDbInventoryHistory.java:153` searches latest rows per UUID before sorting and paging. The SQL and indexes match baseline `a76b6674`. In [the original measurement record](docs/history-query-baseline.md), `player_time` served latest-row lookups at about one row per probe. Archived EXPLAIN and `validation.md` show `player_stream` plus filesort on two recreated 2,000-player fixtures, with 62.1 rows per latest probe in the initial fixture. Post-prune queued deep-page medians were 63.536 ms and 57.338 ms against the tracked 50 ms warm reference. Retention and payload invariants held. This affects browser response and queue occupancy under captures, with no demonstrated Paper tick or production latency regression. Original: P2-02/PATCH-07, checkpoint F.

Use the same query, table statistics, fixture recipe and repeat counts to check plan stability and compare one narrowly scoped query alternative if warranted. Capture latest-label correctness, ties, retention, orphan cleanup and capture queue response. A repeatable pass closes the gap without a change. If the reference still fails, report whether a measured query change is justified and stop at the TEST boundary. Assigned **TEST-01**, QH.

### P2-02 · Final release evidence does not cover reset recovery and all affected runtime contracts

**Origin** Validation gap / suspected issue. **Evidence** Coverage gap.

`MariaDbProfileStorageTest.kt:253` and `:377` exercise schema upgrade and a clean reset. `:439` verifies rollback on SQL delete failure. The account in the hosted workflow is database-scoped and the grant-specific subcase at `:341` executes only when the fixture authenticates as root. XML totals alone do not show that subcase. Archived Paper probes verify ordinary restart, vetoes and both stores, but not the reset interruption, a restore from a retry, or a signed-in Bedrock interaction. `.github/workflows/build.yml` defines a hosted SQL gate whose run status was not established. Original: A, T, C, D, E, I and final TEST-02/Z.

Run one independent, targeted corrected-artifact release checkpoint. Reuse existing suites and disposable runtime fixtures. Include least-privilege schema setup and the positive and missing-ALTER cases on a fixture able to provision both scoped accounts. Match release requirements for optional integrations, and record any missing manual or hosted check separately. Assigned **TEST-02**, Q4.

## 5. Corrective Scope, Cleanup & Testing Strategy

The reset retry fix leads because it governs the recoverability of a destructive operation. It can be developed independently of the editor custody and global bulk work. The editor needs its own scope and acceptance matrix because it couples two inventories, live session changes and stored persistence. Global bulk modification should reuse the runner and terminal result path already tested in other commands. History measurement can use a separate disposable database while corrective changes proceed. A final fresh-chat test verifies the corrected revision and its package.

Use the existing MockBukkit, JSON/MariaDB storage contracts, queue and editor tests. Add narrow coverage within each corrective patch for the defective path. Exercise native Paper custody and SQL restart/restore only with synthetic data and temporary server directories. Use current runner and fixture helpers before adding an abstraction. No confirmed additional dead code remains from the audited patches. Retain the optional provider hooks and compatibility fallbacks pending actual consumer/platform evidence. Leave unmeasured remote database scaling and changes to history indexes outside immediate corrective scope.

## 6. Preferred Corrective Implementation Run Order

### Implementation Run Order Summary

| Run Order | Patch ID | Patch Title | Included Finding IDs | Prerequisites | Complexity | Regression Risk | Recommended Model | Reasoning Effort | Execution Mode | Codex Chat |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | PATCH-01 | Make seasonal reset recovery idempotent | P1-01 | None | High | High | GPT6.2 Sol | High | Start first. Q1 before final validation. | Start a fresh Codex chat |
| 2 | PATCH-02 | Restore safe inventory-editor transfers | P1-02 | None | High | High | GPT6.2 Sol | High | Can overlap PATCH-01 in an isolated checkout and fixture. Q2 before final validation. | Start a fresh Codex chat |
| 3 | PATCH-03 | Bound global-profile bulk modification | P1-03 | None | Medium | Medium | GPT6.2 Sol | Medium | Independent command work. Q3 before final validation. | Start a fresh Codex chat |
| 4 | TEST-01 | Recheck the MariaDB history page reference | P2-01 | None | Medium | Low | GPT6.2 Sol | Medium | Can overlap the patches on a separate database. QH before the readiness decision. | Start a fresh Codex chat |
| 5 | TEST-02 | Validate the corrected release candidate | P2-02 | PATCH-01 through PATCH-03 and TEST-01; Q1–Q3 and QH dispositions | High | Low | GPT6.2 Sol | High | Sequential after integration and targeted gates. | Start a fresh Codex chat |

#### PATCH-01 — Make seasonal reset recovery idempotent

- **Run Order:** 1
- **Included Findings:** P1-01
- **Prerequisites:** None
- **Grouping Rationale:** Archive identity, SQL commit and journal generation are one restart operation.
- **Expected Scope:** StorageRuntime, MariaDbProfileStorage, MariaDbBackup, and the narrowly affected recovery guidance.
- **Testing Infrastructure:** MariaDbProfileStorageTest, a new disposable MariaDB schema and an isolated copy of plugin/player data.
- **Validation Requirements:** Q1. Exercise interruption at both marker boundaries and restore the original archive.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Model Rationale:** High fits the interaction between a durable SQL transaction, local marker writes and replay.

**Chat Rationale:** A focused storage recovery chat keeps the reset's restart states and fixtures together.

**Implementation Prompt — Start a fresh Codex chat**

```text
Correct the seasonal reset retry defect in InventoryNexus. Use the current checkout, record its revision, and verify that StorageRuntime's startup path reads mariadb-seasonal-reset.pending, calls MariaDbProfileStorage.resetInstallation, publishes the generation marker, then removes the pending request. At audited revision 3e974555, MariaDbBackup names each export randomly, so a startup interrupted after SQL deletion commits can run the reset again and publish a newer archive of empty tables. The pre-reset archive is retained, but its identity is ambiguous during recovery. Original: PATCH-01 preserved accepted journal data across restart. Keep that contract.

You may change reset-specific production code, relevant tests and its recovery instructions. Bind the verified pre-reset archive to the request UUID and make startup resume/finalize that request without exporting cleared data as the previous season. Preserve the writer lease, scoped InnoDB transaction, old pending journal entries, existing installation/generation compatibility, restore into an empty schema, and separate schema-upgrade backup flow. Ensure an already-published generation cannot be reset again by its own pending marker. Reuse existing private machinery where possible. A later intentional reset must get its own archive, and a failed backup must prevent deletion.

Use MariaDbProfileStorageTest and synthetic loopback MariaDB. Add focused tests that interrupt startup after the DELETE transaction commits but before the generation marker is published, and after the generation marker is published but before request removal. Resume twice, assert one identified pre-reset archive for that request, compare its SQL rows and pending journal on restore, and verify unrelated tables survive and old native inventory stays out of the new season. Retain clean reset, failed deletion rollback, schema-v1 upgrade and no-admission-on-failed-startup checks. Run the focused DB suite, offline Gradle build and diff checks. Use disposable paths for all resets, restores and failure injection.

Execute only this task. Start by checking the named entry points and current revision. Default to one agent and reuse safe existing fixtures. If materially conflicting changes invalidate the stated premises or a blocking prerequisite fails, report the blocker and stop dependent work. If the issue is already corrected, verify the acceptance cases and report the evidence without reimplementing it.

Finish in roughly 150–250 words or fewer for routine work, using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, explain what the evidence confirms and what remains open. Distinguish measured outcomes from expected benefits. Identify changed externally observable behavior or manual migration, restart or other required steps where relevant.
Changed Files & Improvements — Give one concise technical line per changed file or related group. For validation-only work, state whether files changed and name the artifacts or behavior inspected.
Reviewer Checks — Give one to three focused checks where applicable, with expected behavior. Identify which checks ran and which need manual review.
Validation — Mark relevant results PASS, FAIL, NOT RUN or BLOCKED. Record meaningful counts, skips and environment limits.
Skipped, Failed, or Deviated — Describe material failures, gaps and deviations. Omit the heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-02 — Restore safe inventory-editor transfers

- **Run Order:** 2
- **Included Findings:** P1-02
- **Prerequisites:** None
- **Grouping Rationale:** Deposit and withdrawal share the same inventory custody, session and settlement invariants.
- **Expected Scope:** InventoryViewListener, InventoryCommands, ModifiableInventoryHolder, InventoryDataProvider and minimal storage/native-save integration.
- **Testing Infrastructure:** InventoryEditorTest, both storage contracts, GiveCommandTest for comparison, and a disposable Paper server.
- **Validation Requirements:** Q2. Exercise the normal command, the transfer directions and every custody failure on the applicable stores.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Model Rationale:** High is appropriate for two-party custody across live session and persistent storage boundaries.

**Chat Rationale:** A fresh chat isolates the editor's interaction design and settlement decisions from storage-reset work.

**Implementation Prompt — Start a fresh Codex chat**

```text
Restore the ability to deposit and withdraw items in InventoryNexus's inventory editor. Confirm the baseline a76b6674 InventoryViewListener allowed top/bottom or cursor transfers, while the current listener cancels all input and dispatches only empty-cursor left clicks to the top slots in ModifiableInventoryHolder. The detached two-slot draft now supports rearranging only. Original: P0-03 and PATCH-04 require custody safety and conflict handling for GUI transfers. Keep the detached draft for ordinary moves and preserve its owner, permission, equipment and no-op protections.

You may change the editor and its narrow custody/persistence integration, relevant tests and command help. Implement an explicit deposit and withdrawal operation with the smallest bounded set of gestures that restores those capabilities. Stage item ownership under one transfer identity, validate both endpoints and relevant current slots and permissions at settlement, and reach one recoverable outcome. Preserve exact stack amount and metadata, normal read-only behavior, equipment restrictions and cursor safety. Keep the canonical live/stored path and durable offline slot reload. On a refused or interrupted move, the source item must remain recoverable without a usable second copy. Preserve original behavior of internal moves and unrelated /give. If an endpoint cannot be made recoverable with the available persistence contracts, keep it unavailable and report the exact unresolved case and evidence. Do not mark the editor workflow restored for that endpoint.

Use InventoryEditorTest, storage contract tests and disposable Paper with distinct synthetic editor and target inventories. Test both transfer directions, ample/partial/zero capacity with truthful feedback, metadata and amounts, stale target or editor disconnect, concurrent slot changes, permission revocation, and failures before/during publication and across restart on both stores. For any deferred settlement, verify retry and replay preserve equality between recorded and actual custody. Include unchanged close, a normal internal move, equipment rules and no unrelated slot change. Run focused tests, SQL-enabled tests, build and diff checks.

Execute only this task. Start by checking the named entry points and current revision. Default to one agent and reuse safe existing fixtures. If materially conflicting changes invalidate the stated premises or a blocking prerequisite fails, report the blocker and stop dependent work. If the issue is already corrected, verify the acceptance cases and report the evidence without reimplementing it.

Finish in roughly 150–250 words or fewer for routine work, using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, explain what the evidence confirms and what remains open. Distinguish measured outcomes from expected benefits. Identify changed externally observable behavior or manual migration, restart or other required steps where relevant.
Changed Files & Improvements — Give one concise technical line per changed file or related group. For validation-only work, state whether files changed and name the artifacts or behavior inspected.
Reviewer Checks — Give one to three focused checks where applicable, with expected behavior. Identify which checks ran and which need manual review.
Validation — Mark relevant results PASS, FAIL, NOT RUN or BLOCKED. Record meaningful counts, skips and environment limits.
Skipped, Failed, or Deviated — Describe material failures, gaps and deviations. Omit the heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### PATCH-03 — Bound global-profile bulk modification

- **Run Order:** 3
- **Included Findings:** P1-03
- **Prerequisites:** None
- **Grouping Rationale:** One missed entry point can use the shared bulk admission and outcome code.
- **Expected Scope:** commands/bulkedit/globalprofile/ModifyCommand and minimal existing bulk-edit helper changes.
- **Testing Infrastructure:** QueuedCommandTest, existing BulkEditRunner fixtures and the MariaDbProfileStorageTest over-capacity fixture.
- **Validation Requirements:** Q3. Execute the actual command with mixed target outcomes and verify durable metadata and counts.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits a localized caller conversion with asynchronous completion checks.

**Chat Rationale:** The missed command is independently testable and benefits little from earlier editor or reset context.

**Implementation Prompt — Start a fresh Codex chat**

```text
Correct InventoryNexus's bulkedit globalprofile modify entry point. Verify commands/bulkedit/globalprofile/ModifyCommand still constructs futures for the whole selection, increments an in-memory property success counter before persistence, and sends a summary only after successful allOf. This path predates the review and bypasses BulkEditRunner. Original: P1-05 and PATCH-06 require bounded submission and terminal reporting. Existing queue and over-capacity tests exercise adjacent paths.

You may change this command and the minimum existing bulk runner/result/action code and tests necessary. Route this command through the shared bounded pipeline or its equivalent existing entry point. Keep the current command syntax, accepted properties, confirmation and execution-time permission check. Validate the property before declaring success, report per-target storage failure and unstarted work, and publish the summary on the server thread from terminal outcomes. Reuse the MariaDB publication-waiting data source for bulk work. Preserve this metadata command's behavior of leaving live inventory refresh to its existing login semantics. Avoid altering other bulk actions' storage and refresh behavior.

Add focused command-level coverage for mixed successful, invalid or storage-failed operations, selection beyond configured queue capacity, replacement or shutdown before some targets start, and persisted last-world/load-on-login values after restart on a disposable database. Compare the counts with actual profiles and exercise normal console confirmation with the existing fixture. Run relevant command and DB tests, the default build and diff checks.

Execute only this task. Start by checking the named entry points and current revision. Default to one agent and reuse safe existing fixtures. If materially conflicting changes invalidate the stated premises or a blocking prerequisite fails, report the blocker and stop dependent work. If the issue is already corrected, verify the acceptance cases and report the evidence without reimplementing it.

Finish in roughly 150–250 words or fewer for routine work, using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, explain what the evidence confirms and what remains open. Distinguish measured outcomes from expected benefits. Identify changed externally observable behavior or manual migration, restart or other required steps where relevant.
Changed Files & Improvements — Give one concise technical line per changed file or related group. For validation-only work, state whether files changed and name the artifacts or behavior inspected.
Reviewer Checks — Give one to three focused checks where applicable, with expected behavior. Identify which checks ran and which need manual review.
Validation — Mark relevant results PASS, FAIL, NOT RUN or BLOCKED. Record meaningful counts, skips and environment limits.
Skipped, Failed, or Deviated — Describe material failures, gaps and deviations. Omit the heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### TEST-01 — Recheck the MariaDB history page reference

- **Run Order:** 4
- **Included Findings:** P2-01
- **Prerequisites:** None
- **Grouping Rationale:** The evidence concerns query plans and queue latency, so it can be resolved without modifying production.
- **Expected Scope:** MariaDbInventoryHistory.listPlayers and the fixture documented in docs/history-query-baseline.md.
- **Testing Infrastructure:** MariaDbInventoryHistoryTest, disposable MariaDB 11.4 and the existing fixture recipe or transient equivalent.
- **Validation Requirements:** QH. Measure plans, rows, page latency, short capture queue and retention invariants with repetitions.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** Medium

**Model Rationale:** Medium fits controlled SQL measurement and interpretation of alternate plans.

**Chat Rationale:** A fresh chat separates measurements and interpretation from the patch authors' assumptions.

**Testing Prompt — Start a fresh Codex chat**

```text
Investigate the InventoryNexus MariaDB history player-page timing gap. This is validation-only. Leave tracked files alone and use a disposable database with synthetic data. Verify source and indexes for profile/MariaDbInventoryHistory.listPlayers, which picks each player's latest label by captured_ms DESC and id DESC before name ordering and paging. The audited path is unchanged since a76b6674. The baseline record in docs/history-query-baseline.md used a 50 ms warm local reference and a player_time lookup. Two same-scale local reruns saw player_stream plus filesort and queued deep-page medians of 63.536 and 57.338 ms. Original: P2-02 and PATCH-07 require evidence before changing the query while preserving results and retention.

Use MariaDB 11.4 and recreate the recorded 2,000-player, 124,200-snapshot fixture with ties, renamed labels, three layouts and reused payloads. Use a smaller representative dataset for scale comparison. Record pre/post-write and post-prune counts/statistics, EXPLAIN/ANALYZE plan and rows, repeatable warm first/deep page median, upper-percentile and maximum, and production JDBC timing with cleanup and capture queued. Record sample sizes and actual environment. Check latest labels, ID ordering ties, layout filtering, retained cutoff anchors and payload orphan cleanup with MariaDbInventoryHistoryTest and the fixture. Compare the chosen plan to player_time in disposable queries if needed and keep the same result set. This benchmark measures worker response and queue occupancy.

Close the investigation without edits if the comparable measurements stay within the chosen, documented budget and invariants hold. If existing behavior misses its reference repeatedly, report whether alternate plans remove the miss without harming captures or correctness, what staging budget should govern a decision, and the narrowest evidence-backed follow-up. Stop at measurement and report any blocking defect without changing production. Disclose unavailable measurements and state the effect on confidence.

Execute only this task. Start by checking the named entry points and current revision. Default to one agent and reuse safe existing fixtures. If materially conflicting changes invalidate the stated premises or a blocking prerequisite fails, report the blocker and stop dependent work. If the issue is already corrected, verify the acceptance cases and report the evidence without reimplementing it.

Finish in roughly 150–250 words or fewer for routine work, using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, explain what the evidence confirms and what remains open. Distinguish measured outcomes from expected benefits. Identify changed externally observable behavior or manual migration, restart or other required steps where relevant.
Changed Files & Improvements — Give one concise technical line per changed file or related group. For validation-only work, state whether files changed and name the artifacts or behavior inspected.
Reviewer Checks — Give one to three focused checks where applicable, with expected behavior. Identify which checks ran and which need manual review.
Validation — Mark relevant results PASS, FAIL, NOT RUN or BLOCKED. Record meaningful counts, skips and environment limits.
Skipped, Failed, or Deviated — Describe material failures, gaps and deviations. Omit the heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

#### TEST-02 — Validate the corrected release candidate

- **Run Order:** 5
- **Included Findings:** P2-02
- **Prerequisites:** PATCH-01, PATCH-02, PATCH-03 and TEST-01; targeted results Q1, Q2, Q3 and QH recorded
- **Grouping Rationale:** The final candidate must be checked as one build across overlapping owner, journal and admin contracts.
- **Expected Scope:** Final SHA, JAR, CI evidence, affected command/runtime flows and source-specific test coverage.
- **Testing Infrastructure:** Existing Gradle, MockBukkit and MariaDB integration suites plus disposable Paper and synthetic client fixtures.
- **Validation Requirements:** Q4. Record counts, skip reasons, artifact and environment, and final readiness/disposition.

**Recommended Model:** GPT6.2 Sol

**Reasoning Effort:** High

**Model Rationale:** High fits independent verification across Paper events, both backends and restart boundaries.

**Chat Rationale:** A fresh chat verifies integrated changes without inheriting implementation assumptions.

**Testing Prompt — Start a fresh Codex chat**

```text
Independently validate the corrected InventoryNexus release candidate in a fresh chat. This is validation-only. Leave tracked files and live servers alone. Verify the final Git revision contains a single recoverable archive per MariaDB seasonal reset request, safe bidirectional admin editor transfers for the reported scope, and bounded terminal outcomes for bulkedit globalprofile modify. Check that the history player-page measurement gap has a recorded acceptable result or explicit evidence-based disposition. If any prerequisite or required runtime fixture is missing, stop its dependent release check and report the missing evidence.

Run gradlew.bat build --offline --no-daemon with MariaDB disabled, then build with INVENTORYNEXUS_TEST_MARIADB_PORT, INVENTORYNEXUS_TEST_MARIADB_DATABASE, INVENTORYNEXUS_TEST_MARIADB_USERNAME and INVENTORYNEXUS_TEST_MARIADB_PASSWORD pointing to a fresh loopback fixture. Use Java 21 for Gradle, appropriate Java for the supported Paper version and synthetic data. Count executed, failed and skipped tests from XML, including MariaDbProfileStorageTest and MariaDbInventoryHistoryTest. Inspect the shaded JAR for plugin.yml, HK2 descriptors, locales and notices, record its SHA-256, and check both hosted jobs for the final SHA if available. Account separately for the root-guarded least-privilege subcase of the upgrade test, using disposable accounts to verify a missing ALTER produces actionable feedback and a correctly scoped account upgrades.

Use that exact JAR on disposable standalone Paper with JSON and MariaDB. Validate an outgoing world/mode save at capacity or during failed acceptance, a slow destination read, veto, join and clean quit/restart. Check per-owner item totals, native recovery and admission protection. Confirm valid/rejected group cutover, editor deposit and withdrawal, stale/conflicting draft and permission loss, /give fit/reporting and global modify partial success versus persisted counts. Exercise schema-v1-to-v2 restart, both seasonal reset interruption boundaries, archive restore and first login with old native inventory. Preserve queued permissions and history delivery controls. For a release claiming optional Multiverse, check enforced-mode transition and its inventory on that stack. For a release claiming Bedrock editor acceptance, use a signed-in client on the declared bridge stack and record actual behavior. Record environment and explicit PASS, FAIL, NOT RUN or BLOCKED for each applicable case.

End with the current readiness judgment and one review recommendation. Use Ready within verified scope when required cases pass, Conditionally ready — named checks required when a bounded missing check remains, Not ready — corrective work required for an open material product defect, or Insufficient evidence when evidence does not support a judgment. Recommend NO — Stop after final validation when the evidence closes the original goals and localized fixes, NOT YET — Targeted follow-up only when a named gap or isolated defect remains, or YES — Repeat the comprehensive review when recurring cross-subsystem findings or a broad contract change exceed what targeted work can resolve. State the reasons and the exact remaining action. Do not start another review.

Execute only this task. Start by checking the named entry points and current revision. Default to one agent and reuse safe existing fixtures. If materially conflicting changes invalidate the stated premises or a blocking prerequisite fails, report the blocker and stop dependent work. If the issue is already corrected, verify the acceptance cases and report the evidence without reimplementing it.

Finish in roughly 150–250 words or fewer for routine work, using these headings.
What Changed & Why It Matters — Explain the actual outcome and practical benefit in plain language. For validation-only work, explain what the evidence confirms and what remains open. Distinguish measured outcomes from expected benefits. Identify changed externally observable behavior or manual migration, restart or other required steps where relevant.
Changed Files & Improvements — Give one concise technical line per changed file or related group. For validation-only work, state whether files changed and name the artifacts or behavior inspected.
Reviewer Checks — Give one to three focused checks where applicable, with expected behavior. Identify which checks ran and which need manual review.
Validation — Mark relevant results PASS, FAIL, NOT RUN or BLOCKED. Record meaningful counts, skips and environment limits.
Skipped, Failed, or Deviated — Describe material failures, gaps and deviations. Omit the heading if none. Keep diffs, source excerpts and full logs out of the summary.
```

---

## 7. Validation Checkpoints & Exit Criteria

| Checkpoint and timing | Environment and steps | Required evidence and stop condition |
|---|---|---|
| Q1 · PATCH-01 before integration | Disposable MariaDB and temporary player/plugin data. Run upgrade, reset and marker-interruption tests at pre-generation and pre-request-removal boundaries. Restore the exact archived SQL and journal into a separate empty database. | Archive identity, prior rows/journal digests, final generation and first-login carried state. Stop if the archive can be ambiguous, source data cannot be recovered, unrelated rows change or old items return. |
| Q2 · PATCH-02 before integration | MockBukkit and disposable Java Paper client on both stores. Use different editor/target inventories, all supported endpoints, partial/zero fit, stale sessions, ordinary moves and fault cases. | Compare items and amounts at both endpoints before, immediately after, and after restart. Stop on loss, extra items, ambiguous transfer, unsafe unsupported endpoint or failure feedback mismatch. |
| Q3 · PATCH-03 before integration | Existing command and DB test harnesses, batch larger than the configured capacity. Confirm, inject a target failure, compare durable rows and user feedback, and exercise a controlled stop. | Ordered terminal outcomes with correct successful, failed, and unstarted counts. Stop on eager admission, missing summary or metadata mismatches. |
| QH · TEST-01 before readiness | Separate MariaDB fixture, documented baseline recipe and a smaller corpus. Record production JDBC timing, plans and data invariants before writes and after pruning. | Repeated same-workload timings and plans plus retention/capture checks. A repeatable reference miss requires a disposition with a staging budget and named owner. No unmeasured performance claim. |
| Q4 · TEST-02 after integrated candidate | Offline default and SQL builds, hosted status if available, exact packaged JAR on disposable Paper. Exercise Q1–Q3 and the intersecting original A/C/D/E/I behaviors, native restart recovery and in-scope optional components. | Final SHA and digest, XML counts, runtime fixture versions, scenario outcomes and coverage limits. A material recovery, custody, authorization or terminal reporting failure blocks readiness. A required unresolved platform or hosted gate remains explicitly outstanding. |

A corrected candidate can be ready once material defects are resolved or explicitly dispositioned with ownership, required checks cover the current SHA and distributable, and each compatibility or operator requirement is documented where it applies. Any subsequent change touching an accepted path invalidates the affected check until rerun. Run the integrated suites once on the corrected candidate and retest earlier only where a new change affects the evidence. Verified original behavior outside the corrective surface can retain its existing evidence.

## 8. Audit Finding-to-Task Coverage Matrix

| Audit Finding ID | Origin | Corrective PATCH/TEST or Disposition | Run Order | Validation Checkpoint |
|---|---|---|---|---|
| P1-01 | New patch-induced defect | PATCH-01 · Reset recovery | 1 | Q1, Q4 |
| P1-02 | Regression | PATCH-02 · Editor transfers | 2 | Q2, Q4 |
| P1-03 | Unresolved original finding | PATCH-03 · Global bulk execution | 3 | Q3, Q4 |
| P2-01 | Validation gap / suspected issue | TEST-01 · History measurement and disposition | 4 | QH, readiness decision in Q4 |
| P2-02 | Validation gap / suspected issue | TEST-02 · Independent release validation | 5 | Q4 |

The three corrective patches can be built in isolation. The history measurement requires an unchanged history query and can run independently. Final validation follows the integrated patches and history disposition. No concurrent tasks share a chat, and all tasks have their own fresh-chat entry. Original external importer verification and platform-dependent cleanup remain deferred to an actual supported consumer or platform requirement.

## 9. Final Recommendation — Should the Initial Comprehensive Review Be Repeated?

**NOT YET — Targeted follow-up only**

- Fifteen original findings are verified resolved, with multiple layered tests around transitions, policy, persistence and permissions.
- The remaining defects have identifiable boundaries in reset recovery, editor transfers and one command path. Their corrective tests cover the implicated interfaces and storage contracts.
- The history timing variance needs a controlled repeat and the release artifact needs an independent integration run. Neither requires another unrestricted source review.

Execute the three corrective patches, the history measurement and the final validation. If Q1–Q4 are satisfactory and QH is either within budget or explicitly accepted for release on evidence, change the recommendation to **NO — Stop after final validation**. If the targeted checks reveal repeated failures across independent subsystems, or recovery needs a broader ownership/storage contract change, reconsider **YES — Repeat the comprehensive review** in a fresh chat against the verified corrected revision. That review would focus on the newly exposed contract and its consumers and preserve already verified fixes.

**Confidence** Medium overall. Baseline attribution, the current source findings, and local automated counts are well established. The exact release artifact's runtime matrix, the reset interruption experiment and hosted CI remain open.


