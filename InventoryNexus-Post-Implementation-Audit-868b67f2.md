# InventoryNexus Post-Implementation Audit

## 1. Audit Summary & Current Readiness

**Not ready — corrective work required.** The matching plan is [InventoryNexus-Codebase-Review-d7bff7c6.md](InventoryNexus-Codebase-Review-d7bff7c6.md), added by `2d1793d1`, whose parent is the plan’s stated baseline `d7bff7c6199b21adc9af12e6507db410dd2879bb`; this audit covers `main` at `868b67f21f8538e9a70a89c7ed0560f5010be3fa`. The 40-file cumulative change set includes history and restore, seasonal reset, editor navigation and equipment, legacy decoding, stored-profile discovery, tests, documentation and an enum removal. At audit entry, 218 files had unstaged line-ending changes, `git diff --ignore-cr-at-eol HEAD` showed no content difference, and the index and untracked-file check were clean. Java 21, disposable MariaDB and exact-revision hosted CI passed, and verified prior Paper evidence covers the main restore and reset workflows, while a new disposable ordering test reproduced a navigation regression. There are **0 P0, 0 P1, 2 P2 and 0 P3** findings, including **one confirmed regression and one confirmed patch-induced usability defect**, with two PATCH tasks and one integrated TEST task. [Hosted CI](https://github.com/Crosis47/InventoryNexus/actions/runs/48686949938)

## 2. Original Finding Verification

- **Verified resolved (8).** Original: P1-01, P1-02, P1-03, P2-01, P2-03, P2-04, P2-05, P3-01.
- **Partially resolved (1).** Original: P2-02. The shared request guard prevents stale command results and protects drafts in the tested command and admin paths. A restore completion can still override a newer pending open. See audit P2-01 and PATCH-01.
- **Intentionally deferred (1).** Original: P2-06. Exact custom-stack transfers between the administrator and target need a separate product decision about custody of both inventories. Retain the detached editor, catalog and quantity controls.
- **Other statuses (0).** Implemented with validation pending, unresolved and unable to verify.

Original PATCH-01 through PATCH-06 are present in the current source, with the ordering exception above. PATCH-06 shipped with the discovery change in `bc2c3146`; queue tests ran and the rebuilt shaded JAR has no `ConfirmMode` entry. The original G1 rehearsal has passing synthetic Paper evidence for both reset options and native-only recovery. Applying G1 to an actual reset remains an operator action.

- **PASS · Local build and database.** `gradlew.bat --gradle-user-home .gradle/baseline-home build --offline --no-daemon --rerun-tasks` on Temurin 21.0.12.1 ran eight tasks. JUnit reported 130 passed, 32 MariaDB tests skipped without the connection variables and one opt-in measurement skipped. The default Gradle cache could not resolve the Kotlin plugin offline and exited before tests. The populated project cache resolved it. The shaded JAR contains `plugin.yml`, HK2 registration, locale and notices. A separate run of `test --tests '*MariaDbProfileStorageTest' --tests '*MariaDbInventoryHistoryTest'` with disposable loopback MariaDB 11.4.14 passed 24 profile and eight history tests with zero skips, including archive retry, schema upgrade and refused ALTER. `INVENTORYNEXUS_MEASURE_STORAGE=1` with `test --tests '*MariaDbWarmStateMeasurementTest'` passed separately. At 30,000 rows and 96 scopes, its discovery comparison counted 98 scans and 2,940,000 visits in the previous implementation and one scan with 30,000 visits in batch discovery. [CI test configuration](.github/workflows/build.yml)
- **PASS · Original TEST-01, local performance reference.** The validation-only task uncovered plan sensitivity and the implementation also added a narrow `player_time` hint in `868b67f2`. The audit reused the existing `HistoryGap.java` fixture against the current JAR and built two fresh MariaDB 11.4.14 databases with 2,000 players, three layouts per player, 124,200 initial snapshots and 5,000 payloads each. Latest labels, ties, Spectator filtering, duplicate hiding, `PRE_RESTORE` visibility and all 6,000 retention anchors passed. The changed lookup used `player_time` in every sampled player-page plan before and after pruning, with about one row per latest-row probe. For 30 warm samples per phase, standalone first/deep player-page medians were 11.36–32.62 ms and cleanup–capture–deep-page medians were 26.95–31.70 ms against the 50 ms local reference. The slowest standalone deep-page sample was 61.32 ms. Discarded the harness’s server-side layout-page plan summaries because MariaDB returned plan text the parser could not decode. Production JDBC layout-page assertions and timings completed. [Query and local reference](docs/history-query-baseline.md) · [Current lookup](src/main/java/org/mvplugins/multiverse/inventories/profile/MariaDbInventoryHistory.java#L157)
- **PASS · Original TEST-02 checks with exact-revision evidence.** The archived source ZIP identifies `868b67f2`. The shaded JAR digest `795bed1de133f0850c7a6ca6634df1a7ee120b4fde2bfb35eea363d400314948` matches the copies used on disposable Paper 26.3 build 227 for JSON and MariaDB editor checks, equipment metadata, retained-owner capture and comparison, successful and refused restores, restart, and Clear/Keep recovery. Two optional Multiverse probes failed to enforce Creative with the first world fixture. The same JAR passed with the fixture’s complete Nether world metadata. Exact-revision hosted CI also passed both jobs and explicitly reported 24 profile tests and eight history tests without skips. The Paper evidence was checked by source revision, JAR hash and test logs. The audit reran the local automated checks and investigated the remaining ordering issue separately. [Hosted build and MariaDB checks](https://github.com/Crosis47/InventoryNexus/actions/runs/48686949938)
- **FAIL · Additional ordering check.** A disposable export of `868b67f2` ran one MockBukkit case with `test --tests '*AuditRestoreRaceTest'`. The restore and its backup succeeded. The old `Snapshot #41 · Target` menu reopened and blocked the pending `LaterTarget @ world` view. A separate ordering case with another pending history preview also stayed on snapshot #41 after the #99 result finished.
- **NOT RUN · Signed-in Bedrock and production database latency.** The Paper evidence uses synthetic Java clients and the history timings measure local MariaDB. See §4 for the release scope of those checks.

## 3. Corrective Implementation Plan

Default model **GPT-6.2 Sol**.

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
|---|---|---|---|---|---|
| 1 / PATCH-01 | Keep newer menu requests ahead of restore refreshes | P2-01 | — | Medium | New |
| 2 / PATCH-02 | Identify missing data in history | P2-02 | — | Low | PATCH-01 |
| 3 / TEST-01 | Verify the corrected history and editor workflows | — | PATCH-01, PATCH-02 | Medium | New |

### PATCH-01 — Keep newer menu requests ahead of restore refreshes

- **P2-01 (Regression, confirmed. Original: P2-02).** Completing a confirmed restore can reopen its old snapshot and discard a newer pending view. Current MockBukkit reproduction confirmed that the restore itself completed. At `d7bff7c6`, the direct command’s authorized result could still open after the restore preview. The shared origin guard and open/close invalidation added in `23ca2ca8` now cause the newer result to be discarded. [Restore callback](src/main/java/org/mvplugins/multiverse/inventories/history/InventoryAdminMenu.java#L504) · [Request guard](src/main/java/org/mvplugins/multiverse/inventories/view/InventoryOpenRequests.java#L16) · [Menu lifecycle](src/main/java/org/mvplugins/multiverse/inventories/listeners/InventoryViewListener.java#L93)

**Model** GPT-6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
Work in InventoryNexus. In src/main/java/org/mvplugins/multiverse/inventories, inspect history/InventoryAdminMenu.confirmRestore, view/InventoryCommands.open, view/InventoryOpenRequests and listeners/InventoryViewListener. Confirm Restore starts an asynchronous backup and restore. Its completion reopens the snapshot if the confirm menu is still visible. A newer /inventorynexus view, modify or history preview can be pending while that menu stays visible. The restore refresh changes the origin and the menu lifecycle clears the newer request. The reproduction used restore snapshot #41 plus a deferred view of another player. It expected LaterTarget @ world and still saw Snapshot #41 · Target. A newer pending history preview showed the same symptom.

Make the automatic return to preview obey the same viewer-session, origin and request ordering as normal async opens. Track it from confirmation, before starting the restore. Use the existing shared tracker or an equivalent narrow change so the older completion cannot consume or cancel a newer request. Leave the restore transaction independent of navigation. An already confirmed restore still finishes and reports its outcome to the authorized session under the existing rules. A current restore can return to its preview after either result; a closed, replaced or superseded view cannot. Preserve close-to-save behavior, permission and target freshness checks, durable pre-restore backup, request cleanup on quit/shutdown and the protections against stale command results.

Extend HistoryMenuTest’s deferred pre-restore backup case and reuse the deferred command fixture in InventoryEditorTest. While the restore confirm menu is visible, start a deferred command for a second target or a deferred history preview, finish the restore first, then finish the newer request. Assert that the restore result remains correct, the old preview does not reopen and the newer view appears. Exercise the reverse completion order, the ordinary return without a competing action, and lost menu/session/permission where relevant. Run HistoryMenuTest, InventoryEditorTest and the Java 21 default build. Keep the change within menu delivery and its tests.
Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-02 — Identify missing data in history

- **P2-02 (New patch-induced defect, confirmed. Original: P1-01).** History now omits sections whose ownership is uncertain. When main inventory is omitted, its preview looks empty even if the player carried items. The fully omitted manual capture returns the same empty result used for duplicates and Spectator, and the command’s explanation omits uncertain ownership. Equipment already distinguishes empty slots from uncaptured sections. [History ownership filter](src/main/java/org/mvplugins/multiverse/inventories/history/InventoryHistory.java#L114) · [Manual result](src/main/java/org/mvplugins/multiverse/inventories/commands/HistoryCommand.java#L181) · [Preview rendering](src/main/java/org/mvplugins/multiverse/inventories/history/InventoryAdminMenu.java#L454)

**Model** GPT-6.2 Sol — Low

**Implementation Prompt — Continue in PATCH-01's Codex chat**

```text
Work in InventoryNexus. Under src/main/java/org/mvplugins/multiverse/inventories, inspect history/InventoryHistory.capture and owners, commands/HistoryCommand.capture, and history/InventoryAdminMenu.showInventory, previewDetails and copyEquipment. After a bypass some or all carried sections can be withheld because their owner is unverified. The manual command lists unchanged data and Spectator as the reasons for an empty capture result. The snapshot view renders an uncaptured main inventory as blank slots. Equipment already has a Not captured label. Make the manual no-snapshot result account for unverified ownership without asserting any specific cause when the result is ambiguous. Make the snapshot details clearly distinguish uncaptured main inventory from a captured but empty one. Use HistoryInventory.hasSection for the display, including old partial snapshots, and prefer concise wording. Keep carried-owner attribution, current and outgoing capture rules, payload and owner encoding, permission/session checks, deduplication, restore eligibility and existing optional APIs compatible. No new format, command, inference about old rows or restore behavior.

Extend the existing fully bypassed and mixed-route fixtures in GameModeChangeTest or WorldChangeTest for command output as appropriate, and use HistoryMenuTest for the preview. Assert helpful feedback when a manual capture is skipped for uncertain owners. Assert that a partial snapshot labels main inventory as uncaptured without exposing carried items, that a captured empty inventory is distinguishable and that normally captured items and equipment labels render as before. Run the focused history/transition tests and check PATCH-01's navigation behavior if touching its menu code.
Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### TEST-01 — Verify the corrected history and editor workflows

Verify restore completion and newer menu delivery together, including partial history and the preserved restore safeguards.

**Model** GPT-6.2 Sol — Medium

**Testing Prompt — Start a fresh Codex chat**

```text
Validation only. In the final InventoryNexus checkout, first confirm that an automatic preview refresh from a confirmed restore uses request ordering and cannot discard a newer view, that the manual no-snapshot command acknowledges uncertain ownership, and that the snapshot details identify uncaptured main inventory. If any prerequisite is absent, report it and stop the readiness assessment. Do not edit production or tracked test files.

Build the shaded JAR on Java 21 with gradlew.bat build, adding the checkout's prepared Gradle cache and --offline if needed. Run the final HistoryMenuTest, InventoryEditorTest, HistoryCommandTest and the world/game-mode veto tests. Use the normal Gradle test task with INVENTORYNEXUS_TEST_MARIADB_PORT, INVENTORYNEXUS_TEST_MARIADB_DATABASE, INVENTORYNEXUS_TEST_MARIADB_USERNAME and INVENTORYNEXUS_TEST_MARIADB_PASSWORD supplied by a fresh disposable loopback MariaDB 11.4 fixture. Check executed and skipped counts for MariaDbProfileStorageTest and MariaDbInventoryHistoryTest. Check the JAR's digest, plugin.yml, HK2 descriptor and removed ConfirmMode entry. Inspect the final diff before reusing the earlier SQL timing or seasonal-reset evidence. Rerun an affected storage check only if intervening changes touched its contract.

On disposable Paper 26.3 with that JAR and synthetic players, exercise same-owner restore with a committed pre-restore snapshot and refusal of a different owner's snapshot. Check that a newer command or admin history preview wins if both finishes occur in either order. Use deterministic MockBukkit timing where delaying delivery on Paper is impractical, and report which ordering was actually exercised on Paper. Verify that ordinary restore completion still previews the result, denied or closed views stay closed, and a superseded response cannot close or save a newer editor draft. Verify carried-owner capture and comparison after a veto, the omitted-section labels, and preserved valid armor handling. Report signed-in Bedrock only if it was actually tested. Keep live player files, production databases and deployments out of scope.

Give a readiness judgment and reassess whether a full review is worthwhile. Choose NO if the targeted checks pass and no credible systemic issue remains, NOT YET if named evidence or localized corrections remain, or YES only if new evidence shows a broader contract failure or widespread unresolved issues. Give the smallest next action for any failed check.
Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

## 4. Outstanding Reviewer Actions & Risks

- **Original G1 · Before a real seasonal reset.** On a disposable server, restore the matching stopped-server native player data, InventoryNexus directory and scoped MariaDB export into empty destinations. Confirm the expected request UUID, native-only item, old position and progression. Stop if the restored state or archive cannot be verified. The audit used synthetic evidence only. [Seasonal reset runbook](docs/migration.md#seasonal-reset)
- **Bedrock · Release claim only.** If claiming Bedrock compatibility for this release, use a signed-in Geyser/Floodgate client on a disposable Paper server with the corrected JAR. Open the history preview and editor, confirm that omitted-section details can be read and that opening a newer view during restore leaves the requested view visible. Withhold the Bedrock claim if that check is unavailable or fails. [Release roadmap](docs/roadmap.md)
- **Historical snapshots.** Rows recorded by older builds after a veto may already carry an incorrect ownership label. Verify a suspect row’s provenance before restoring it. Its original route cannot be recovered from the stored row alone. [History compatibility](docs/architecture.md#mariadb-inventory-history)
- **Database timing.** The 50 ms reference is for the measured warm local workload. Remote latency, sustained concurrent writers and larger populations remain unmeasured. Reopen targeted performance work if comparable deployment measurements show user-visible queuing.

## 5. Final Recommendation — Repeat the Initial Comprehensive Review?

**NO — Stop after final validation. Confidence: High within the audited scope.** The failed navigation case and the missing coverage labels have localized remedies. The current checkout has independent evidence for retained ownership, reset recovery, database lookup, legacy decoding and equipment behavior. Complete both corrections and run the integrated TEST-01 before release. Reconsider a broader review if integrated validation exposes repeated failures across ownership, persistence or recovery, or if a later change alters those shared contracts.
