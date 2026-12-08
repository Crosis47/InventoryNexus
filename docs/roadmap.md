# InventoryNexus roadmap

InventoryNexus includes standalone operation, the optional Multiverse adapter, global and group-specific game-mode sharing, and a backend-neutral profile storage contract. Phase 4 includes a selectable MariaDB build for staging.

| Phase | Work and acceptance |
| --- | --- |
| 1. Standalone foundation | Implemented and checked on real Paper with and without Multiverse. The optional dependency fallback, coexistence guard, and copied-data cutover passed with disposable data. |
| 2. Granular game-mode sharing | Implemented global rules, group overrides, and mode-independent locations. The existing `SURVIVAL` entry supplies the canonical value. Test coverage includes omitted, empty, all, exclusion and optional-share settings, and real Paper verified enforced destination modes. A dry-run tool for consolidating conflicting existing values remains migration work. |
| 3. Storage contract | Implemented UUID-based logical profile identities, storage-backed reads that distinguish absence from failure, and logical cache, clone and delete operations. JSON remains the default. Contract tests and disposable Paper restarts verified copied development and Multiverse-Inventories profiles. Production-sized validation remains a staging check. |
| 4. SQL | MariaDB is selectable with a verified JSON import or explicit fresh initialization. Gameplay uses warm profiles and a durable write journal. Production-scale validation remains open. MySQL and SQLite remain planned while development continues on MariaDB. |
| 5. History | MariaDB supports live inventory capture every 30 seconds by default, lifecycle and manual snapshots, content deduplication, and 48-hour retention with a cutoff checkpoint. Read-only commands list snapshots and show items. |
| 6. Recovery and audit | Read-only inspection by time or snapshot ID and comparisons for matching profile owners are implemented. Snapshot list filters by group, mode, and trigger remain open. Next, implement selective restoration, protected undo and audit records. Coordinate online and offline recovery with transitions, reconnects and restarts. |
| 7. Administration | The history browser lists players, recorded worlds and groups, game-mode profiles when enabled, and snapshots with read-only previews. Complete trigger filters, graphical comparisons and recovery controls, resumable dry-run and migration tooling, conflict resolution, and named mode groups. Run full standalone and Multiverse regression, Geyser and Floodgate checks, and performance testing. |
