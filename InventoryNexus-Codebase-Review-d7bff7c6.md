# InventoryNexus Codebase Review

## 1. Review Summary

InventoryNexus has a standalone Paper bootstrap, recoverable writes for JSON and MariaDB, and integration tests for the highest-risk storage paths. History can record carried items against the wrong profile after a veto, the seasonal reset instructions miss a required native backup at confirmation, and a shared legacy parser can interfere with concurrent profile loads. The previous audit’s reset-archive retry and global-profile bulk findings have current implementations and passing regression coverage. This review covers `d7bff7c6199b21adc9af12e6507db410dd2879bb` on `main` with a clean starting tree. It identifies **0 P0, 3 P1, 6 P2 and 1 P3** findings, including one deferred feature decision, across **6 PATCH and 2 TEST tasks**.

**Baseline.** Java 21 builds passed with 122/153 tests by default and 152/153 on disposable MariaDB 11.4.14, with 31 and 1 expected skips respectively. The shaded JAR passed structural checks, and that same artifact passed both advancement options and restart checks on Paper 26.3 build 227 with synthetic Java clients. The current-revision diff passed its whitespace check, and a targeted query of 16 Maven coordinates returned no advisory matches. Hosted CI, signed-in Bedrock, production latency and end-to-end reproduction of the new source findings remain unverified. [OSV advisory database](https://osv.dev/)

## 2. Implementation Plan

Default model **GPT-6.2 Sol**. Effort is listed for each task.

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
|---|---|---|---|---|---|
| 1 / PATCH-01 | Use retained owners for history | P1-01 | — | High | New |
| 2 / PATCH-02 | Protect native data before reset | P1-02, P2-01 | G1 | High | New |
| 3 / PATCH-03 | Make legacy reads concurrency-safe | P1-03 | — | Medium | New |
| 4 / PATCH-04 | Guard delayed views and equipment edits | P2-02, P2-03 | — | Medium | New |
| 5 / PATCH-05 | Avoid repeated warm-map scans | P2-04 | — | Medium | New |
| 6 / PATCH-06 | Delete dormant queue code | P3-01 | — | Low | PATCH-03 |
| 7 / TEST-01 | Recheck the history latency reference | P2-05 | — | Medium | New |
| 8 / TEST-02 | Verify the final JAR on disposable Paper | — | PATCH-01, PATCH-02, PATCH-03, PATCH-04, PATCH-05, PATCH-06, G1 | High | New |

### PATCH-01 — Attribute history to the inventory owner

- **P1-01** — History resolves ordinary captures and live comparisons from the player’s physical world and mode even when a cancelled handoff leaves the source inventory in use. This can attribute source items to the destination and make a mislabeled row eligible for restore there. The existing veto tests confirm the retained owner. History attribution follows directly from the capture and compare call sites. [History capture and comparison](src/main/java/org/mvplugins/multiverse/inventories/history/InventoryHistory.java#L84), [Veto custody](src/main/java/org/mvplugins/multiverse/inventories/listeners/ShareHandleListener.java#L399)

**Model** GPT-6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
In InventoryNexus, start at src/main/java/org/mvplugins/multiverse/inventories. InventoryHistory.capture(Player, HistoryTrigger) and compareToCurrent resolve the physical world and mode. ShareHandleListener.playerGameModeChange and changeWorldOwner preserve the source owner after a share veto, as the existing GameModeChangeTest and WorldChangeTest assert. Periodic, manual, disconnect, death, shutdown and admin-edit captures can then record source items under another owner. WorldChangeShareHandler and GameModeShareHandler already supply outgoing context explicitly. SnapshotRestore.validateOwners trusts the recorded layout when deciding if a row belongs to the destination.

Use the authoritative carried ownership already tracked by PlayerInventoryCheckpoints and the existing policy/routing services. Keep the relevant outgoing context until the handoff commits. Define how to omit or diagnose ambiguous routes, including bypassed shares, and keep cursor coverage and labels consistent with the chosen active mode. Share one owner calculation between ordinary capture and live comparison. Preserve explicitly requested outgoing capture, spectator exclusion, saved layout encoding and ID/time selectors. Keep existing rows readable. Document that historical rows from a veto cannot safely be relabeled from stored data alone. Keep restore’s current owner, target/session and pre-image checks.

Extend the veto and history fixtures. Use distinct items in separate source and destination profiles, cover both world and mode veto, capture and compare while the source remains active, then reconcile successfully. Assert that source items cannot be offered as a destination restore, ordinary captures and mixed-share layouts remain compatible, and outgoing/death/disconnect captures still reflect the inventory they actually sampled. Run the focused tests and the existing MariaDB history suite on a disposable database.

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

### PATCH-02 — Make seasonal reset recovery explicit

- **P1-02** — Reset confirmation identifies the automatic database backup but gives no pre-reset instruction to preserve native player data. First login rewrites carried items, Ender Chest, position and stats. An item that exists only in native player data cannot come back from the SQL archive. [Reset confirmation](src/main/java/org/mvplugins/multiverse/inventories/history/InventoryAdminMenu.java#L151), [Archive scope](src/main/java/org/mvplugins/multiverse/inventories/profile/MariaDbBackup.java#L53), [Native reset](src/main/java/org/mvplugins/multiverse/inventories/handleshare/ReadOnlyShareHandler.java#L72)
- **P2-01** — Advancement clearing treats an unresolved path as success and can guess the first loaded world if reflective lookup is unavailable. The fallback is present in source. The normal Paper 26.3 clear path passed the disposable smoke test. [Advancement lookup and archive](src/main/java/org/mvplugins/multiverse/inventories/profile/SeasonalAdvancements.java#L20)

**Model** GPT-6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Review docs/migration.md and docs/permissions.md, and the classes StorageCommand, SeasonalReset, InventoryAdminMenu.confirmSeasonalReset, StorageRuntime.start/openMariaDb, MariaDbBackup, SeasonalAdvancements and ReadOnlyShareHandler.startSeason under src/main/java/org/mvplugins/multiverse/inventories. The SQL/journal archive leaves out Minecraft player data. A native-only item and the old position or stats can be overwritten on first join. Put the required stopped-server copy of native player data and matching plugin data at the point of confirmation in both paths and in the reset runbook. Clearly distinguish what is automatically archived and what the operator must copy before applying a reset. Keep the operation and its confirmation usable with a coordinated external backup. Avoid an automatic full-world backup system.

For Clear Advancements, resolve an authoritative main-world advancement root on supported Paper layouts and validate it before the first destructive step. SeasonalAdvancements.worldRoot currently guesses from the first loaded world or returns null. SeasonalAdvancements.archive silently returns for null. Fail with an actionable message and retain the pending request when the root is unverified. A known valid root with genuinely absent advancement files is an empty successful case. Preserve request UUIDs, ZIP reuse, writer lease, admission guard, transactional SQL, resumable generation publication and Keep Advancements.

Use synthetic fixtures only. Extend MariaDbProfileStorageTest’s existing interruption and restoration tests. Cover both Paper directory layouts, known empty advancement data, unavailable root, archive failure and retry, and preservation of unrelated tables. Confirm the unavailable-root path leaves old SQL rows intact and no success marker is published. Prove that a matching stopped-server native copy plus the SQL/journal archive restores a native-only item and old position; exercise Clear and Keep on disposable Paper and verify that next-season data survives another restart. G1 governs any staging or real reset; use the fixture for implementation testing.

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

### PATCH-03 — Isolate legacy JSON parser state

- **P1-03** — `LegacyParsers` shares a mutable json-smart parser across concurrent profile reads. The dependency bytecode confirms reused input and cursor fields. Valid legacy locations or potion data can therefore fail to load or be read incorrectly under concurrent access. [Legacy parser](src/main/java/org/mvplugins/multiverse/inventories/util/LegacyParsers.java#L22), [Concurrent profile reads](src/main/java/org/mvplugins/multiverse/inventories/profile/FlatFileProfileStorage.java#L111)

**Model** GPT-6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
In src/main/java/org/mvplugins/multiverse/inventories/util/LegacyParsers.java, replace the shared mutable JSONParser used by parseLocation(String) and parsePotionEffects(String) with isolated parse state. Keep the existing flags and old string, map and list compatibility through share/LocationSerializer.java and share/PotionEffectSerializer.java. json-smart 2.6.0 caches JSONParserString inside each parser. JSONParserString assigns mutable input and cursor state, while profile/FlatFileProfileStorage.readProfile can decode different players concurrently. Inspect the existing per-call parser use in profile/PlayerProfileJsonSerializer.java and keep the fix similarly small. No new parser library, migration, or normal-path change.

Use the current MockBukkit and ProfileStorageContractTest fixtures with valid synthetic legacy records, using distinct coordinates/effects and concurrent reads across files. Assert that both valid records retain their own data and that malformed-record behavior and modern serialization stay compatible. Use a bounded repeat or a deterministic structural check if the old race is hard to schedule. Run the pertinent fixture and the default build. Report whether a bad read reproduced and the verification that isolated state.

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

### PATCH-04 — Keep inventory editor actions predictable

- **P2-02** — `/view` and `/modify` recheck permission and session, but an old asynchronous read can still replace a newer view. Opening it can close and save an unrelated draft. [Command open](src/main/java/org/mvplugins/multiverse/inventories/view/InventoryCommands.java#L42), [Admin request guard](src/main/java/org/mvplugins/multiverse/inventories/history/InventoryAdminMenu.java#L548)
- **P2-03** — The editor’s material-name checks reject valid vanilla equipment such as Elytra or a carved pumpkin in the matching armor slot. [Equipment rules](src/main/java/org/mvplugins/multiverse/inventories/view/InventoryGUIHelper.java#L137)

**Model** GPT-6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
Under src/main/java/org/mvplugins/multiverse/inventories, InventoryCommands.open delivers a completed /inventorynexus view or modify request after verifying session and permission, regardless of a newer request or a changed open inventory. InventoryAdminMenu.request already verifies a per-viewer token plus the originating view. Share or mirror that narrow invariant for command opens and admin inventory open requests so only the current authorized request can replace menus. Clear request state on terminal completion/lifecycle and keep close-to-save semantics for intentional navigation. Keep authorization and snapshot freshness checks at the existing boundaries.

InventoryGUIHelper.isValidItemForSlot uses _HELMET/_CHESTPLATE/_LEGGINGS/_BOOTS suffixes for slots 36–39. Replace the suffix cases with supported Paper/Bukkit equipment metadata, validating the effective slot for native equipment and supported custom items. Retain single-item armor handling, off-hand and draft behavior. Verify the existing public helper’s padding/filler contract and use the smallest API supported on the project's Paper 1.21.10 compile baseline and Paper 26.3 runtime. Keep scope to current editor controls; no transfer or custody overhaul.

Extend InventoryEditorTest and reuse the deferred-request pattern in HistoryMenuTest. Complete two command requests out of order and race a command request with a newer admin menu, then check that a stale response cannot close or save a draft. Exercise permission loss and replacement session. Cover Elytra, valid headgear, regular armor, invalid slots and draft commit, using Paper for component cases that MockBukkit cannot represent.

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

### PATCH-05 — Batch current-profile discovery

- **P2-04** — Current Inventory runs a full synchronized MariaDB warm-map scan per scope after discovering all scopes. The completed futures can keep those scans on the server thread. Scan growth is confirmed by source. Production latency has not been measured. [Discovery loop](src/main/java/org/mvplugins/multiverse/inventories/view/InventoryDataProvider.java#L95), [Warm lookup](src/main/java/org/mvplugins/multiverse/inventories/profile/MariaDbLiveStorage.java#L115)

**Model** GPT-6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
InventoryAdminMenu.browseCurrentProfiles calls view/InventoryDataProvider.listProfiles and listStoredProfiles in src/main/java/org/mvplugins/multiverse/inventories. The helper lists every group and world, then asks each scope for the selected player’s types. MariaDbLiveStorage.listContainers and listProfileTypes each scan the warm map. Their completed futures can run the chain inline on the Bukkit thread. Reduce MariaDB discovery to a player-scoped batch pass or an equivalent measured lookup over authoritative warm state. Preserve the locally accepted journal overlay and avoid reading SQL for a stale replacement view. Use the current sequential scoped file reads as the JSON fallback. Keep the public profile and integration contract compatible. Prefer a single bounded scan first. Add a maintained index only if measurement warrants its memory and write cost.

Use ProfileStorageContractTest, MariaDbProfileStorageTest, HistoryMenuTest and the opt-in MariaDbWarmStateMeasurementTest fixture as appropriate. Verify identical selections and keys with pending writes, mixed world/group ownership, live-only routes, absent records, and spectator/unknown profiles. Check visited rows or scan counts as scope count grows at fixed storage size and record before/after timings with fixture sizes. Check clone/delete/restart only where the chosen implementation affects them. Leave the separate history queries untouched.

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

### PATCH-06 — Remove the unused confirmation enum

- **P3-01** — `internal/command/queue/ConfirmMode` has no source, test, resource, or HK2 registration reference. Confirmation already uses `CommandQueueManager` and `CommandQueuePayload`. [Unused enum](src/main/java/org/mvplugins/multiverse/inventories/internal/command/queue/ConfirmMode.java#L6), [Active queue](src/main/java/org/mvplugins/multiverse/inventories/internal/command/queue/CommandQueueManager.java#L31)

**Model** GPT-6.2 Sol — Low

**Implementation Prompt — Continue in PATCH-03's Codex chat**

```text
Remove src/main/java/org/mvplugins/multiverse/inventories/internal/command/queue/ConfirmMode.java after rechecking references in the current checkout, including resources and the generated HK2 descriptor. The internal enum contains only unused policy values. Preserve the active confirmation timeout, permission and sender checks, and command syntax. Run QueuedCommandTest and confirm the shaded JAR no longer includes the enum. Preserve the deprecated public player-data extractor and its NBT dependency unless an explicitly approved compatibility decision covers external consumers.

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

### TEST-01 — Check history query plan stability

- **P2-05** — The earlier audit recorded slow `listPlayers` plans on two recreated MariaDB datasets. The latest player-page query still selects and sorts one row per player before applying the page limit. The optimized access path and runtime impact on this revision remain unverified. [Player page query](src/main/java/org/mvplugins/multiverse/inventories/profile/MariaDbInventoryHistory.java#L157), [Historical benchmark](docs/history-query-baseline.md), [Prior audit](InventoryNexus-Post-Implementation-Audit.md#p2-01--history-player-pages-are-sensitive-to-mariadbs-selected-index)

**Model** GPT-6.2 Sol — Medium

**Testing Prompt — Start a fresh Codex chat**

```text
Validation only. Reuse the MariaDB 11.4 history fixture or the reproducible recipe in docs/history-query-baseline.md. Inspect src/main/java/org/mvplugins/multiverse/inventories/profile/MariaDbInventoryHistory.java listPlayers, listInLayouts and cleanBefore. The current player browse query excludes Spectator rows and does a latest-row lookup for each player. Existing notes describe about 9 ms warm page medians on the preferred plan and the earlier audit measured 57–64 ms warm queued deep-page medians when a different index was selected. Establish current results on two independently built synthetic fixtures with 2,000 players, three layouts, about 124,200 snapshots, 5,000 payloads, one deep player, ties and renamed labels. Include before and after pruning, repeat warm samples, record real plan/actual rows and comparable first/deep page, cleanup and cleanup–capture–page timings.

Verify correct latest labels and ties, Spectator filtering, visible pre-restore rows and deduplication, retention anchors and payload cleanup before interpreting latency. Compare to the existing 50 ms warm local queue reference. A stable pass closes the investigation. A repeatable miss with a materially worse plan justifies a measured follow-up proposal. State the plan and size that reproduced it. Report any fixture mismatch and remote/production uncertainty separately. Use existing harness and synthetic data. Make no product changes.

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

### TEST-02 — Verify the corrected release candidate

Verify the corrected JAR, reset recovery and the affected Paper workflows with disposable data.

**Model** GPT-6.2 Sol — High

**Testing Prompt — Start a fresh Codex chat**

```text
Validation only. Use the final InventoryNexus revision. First verify that ordinary history uses retained owners after veto, seasonal reset explains and protects native recovery, legacy parses use isolated state, stale inventory requests cannot replace a newer menu, valid Paper equipment is accepted, the current-inventory browser batches MariaDB discovery, and ConfirmMode is absent from source/artifact. If an implementation is missing, report the missing prerequisite and stop before declaring release readiness.

Build the shaded artifact on Java 21. Reuse the Gradle/JUnit MockBukkit and MariaDB integration fixtures with a disposable loopback database. Inspect the two SQL suites’ JUnit counts and run the schema update/ALTER positive and refusal cases with disposable provisionable accounts. Record the JAR digest and check plugin.yml, HK2 descriptors, locale and notices. Use copies of that JAR on disposable Paper 26.3 and its matching Java. Check JSON standalone and MariaDB, one optional Multiverse-Core enforced mode transition, and a cancelled owner transition followed by history capture/compare. Exercise a same-owner pre-restore and a refused cross-owner restore, exact native equipment editing, draft conservation/permission refusal, and no stale menu reopen. Check Clear and Keep Advancements, restoration of the SQL archive and matching stopped-server native backup, and reset retry around the SQL commit/marker boundary by reusing the existing seeded fixtures. Verify unchanged player data on refused restore, unrelated SQL rows intact, and newly earned items surviving restart. G1 applies to reset operations. Cite same-revision history query plan and timing evidence if available; mark that measurement separately from correctness validation.

Report hosted workflow status only with evidence for the exact revision. Treat any required real Bedrock acceptance as a separate signed-in check. No product changes, live data, deployment, or general-purpose retest.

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

## 3. Outstanding Reviewer Actions & Risks

- **G1 — Seasonal reset recovery (PATCH-02, TEST-02).** Before scheduling a real reset, rehearse restoration on a disposable copy with an offline player’s native-only item and advancement progress. Before applying the scheduled reset to real data, stop the server and preserve matching copies of native player data, plugin markers and journals, and the scoped database. Restore the matching set into disposable paths and an empty schema. Proceed only when the pre-reset item, position and progression load and the SQL archive is tied to the expected request. Stop with the original data and markers intact if the root, archive or generation cannot be verified. [Recovery procedure](docs/migration.md#seasonal-reset)
- **P2-06 — Exact item transfers require a product decision.** The prior editor allowed transfers through the administrator’s inventory. The current editor safely detaches its draft and now offers a vanilla catalog and quantity controls. Those controls cannot move an existing custom stack with its original metadata into or out of a target inventory. Defer transfer work until maintainers confirm that workflow is required. Treat it as a separate two-inventory custody change if approved. [Current click routing](src/main/java/org/mvplugins/multiverse/inventories/listeners/InventoryViewListener.java#L54), [Prior audit](InventoryNexus-Post-Implementation-Audit.md#p1-02--inventory-editor-no-longer-transfers-items-to-or-from-a-player)
- **Hosted verification.** GitHub’s Actions API returned HTTP 404 for the reviewed revision. A maintainer with repository access should verify both jobs for the candidate SHA and check that the MariaDB profile and history suites ran without skips. The rollout still requires a signed-in Geyser/Floodgate inventory and menu check if Bedrock compatibility is part of the release claim. [Build workflow](.github/workflows/build.yml), [Release roadmap](docs/roadmap.md)
