# InventoryNexus roadmap

InventoryNexus includes standalone operation, the optional Multiverse adapter, global and group-specific game-mode sharing, and a backend-neutral profile storage contract. Phase 4 includes a selectable MariaDB build for staging.

| Phase | Work and acceptance |
| --- | --- |
| 1. Standalone foundation | Implemented and checked on real Paper with and without Multiverse. The optional dependency fallback, coexistence guard, and copied-data cutover passed with disposable data. |
| 2. Granular game-mode sharing | Implemented global rules, group overrides, and mode-independent locations. The existing `SURVIVAL` entry supplies the canonical value. Test coverage includes omitted, empty, all, exclusion and optional-share settings, and real Paper verified enforced destination modes. A dry-run tool for consolidating conflicting existing values remains migration work. |
| 3. Storage contract | Implemented UUID-based logical profile identities, storage-backed reads that distinguish absence from failure, and logical cache, clone and delete operations. JSON remains the default. Contract tests and disposable Paper restarts verified copied development and Multiverse-Inventories profiles. Production-sized validation remains a staging check. |
| 4. SQL | MariaDB startup automatically opens an existing installation, upgrades its schema with a backup, imports JSON, or initializes an empty store. Gameplay uses warm profiles and a durable write journal. Production-scale validation remains open. MySQL and SQLite remain planned while development continues on MariaDB. |
| 5. History | MariaDB supports live inventory capture every 30 seconds by default, lifecycle and manual snapshots, content deduplication, and 48-hour retention with a cutoff checkpoint. Read-only commands list snapshots and show items. |
| 6. Recovery and audit | Inspection and comparisons are available by time or snapshot ID. The preview offers confirmed restoration of captured carried items to matching live profiles and records a pre-restore snapshot. Extend recovery with independently selectable shares, offline restoration and audit records. |
| 7. Administration | The history browser lists players, recorded worlds and groups, game-mode profiles when enabled, and snapshots with read-only previews. Complete trigger filters, graphical comparisons and recovery controls, resumable dry-run and migration tooling, conflict resolution, and named mode groups. Run full standalone and Multiverse regression, Geyser and Floodgate checks, and performance testing. |
