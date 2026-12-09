# Inventory history query baseline

Measured on disposable MariaDB 11.4.14 with the current InnoDB history schema, local Windows storage, and one client. The synthetic fixture started with 2,000 players, three ownership layouts per player, 124,200 snapshots, and 5,000 distinct 2 KiB payloads. Each regular player had 60 snapshots. One player had 4,200 extra snapshots to exercise deep pages. The fixture included timestamp ties, historical labels, and shared payloads. The write phase added one newer, renamed snapshot per player. Retention then drained 128-row batches to the cutoff, leaving 66,200 snapshots and 4,000 payloads. Counts at the start of each measurement phase were 124,200, 125,304, and 66,200 snapshots. The second count includes the first phase's seven live cleanup samples.

SELECT and DELETE statement times are MariaDB `ANALYZE FORMAT=JSON` server times in milliseconds, shown as median / maximum of seven warm samples. DELETE probes rolled back. The cleanup transaction used the production statement order and committed, with a temporary table and SQL loop for the per-ID deletes. The browser requests used limit 21 and offsets 0 / 1,800 for players and 0 / 2,400 for snapshots across two layouts. `listLayouts` and `cleanBefore` take no page offset.

| Operation | Initial | After writes | After pruning |
| --- | ---: | ---: | ---: |
| `listPlayers`, first | 9.530 / 9.800 | 12.060 / 12.999 | 8.506 / 9.006 |
| `listPlayers`, deep | 9.827 / 10.865 | 9.460 / 9.911 | 8.650 / 8.731 |
| `listLayouts`, busiest player | 0.872 / 0.898 | 0.901 / 0.928 | 0.875 / 0.914 |
| `listInLayouts`, first | 0.053 / 0.057 | 0.053 / 0.074 | 0.054 / 0.060 |
| `listInLayouts`, deep | 3.722 / 4.375 | 3.906 / 4.630 | 3.638 / 3.798 |
| `cleanBefore`, select expiry candidates | 0.433 / 0.445 | 0.422 / 0.433 | 7.306 / 7.455 |
| `cleanBefore`, delete one snapshot by ID | 0.056 / 0.064 | 0.054 / 2.204 | 0.051 / 0.067 |
| `cleanBefore`, delete orphan payloads | 8.958 / 9.909 | 8.503 / 9.483 | 6.323 / 6.547 |
| `cleanBefore`, complete transaction | 17.259 / 19.947 | 17.970 / 19.447 | 16.146 / 16.422 |

The cleanup transaction row uses six warm samples per phase after discarding the first. The initial first transaction took 75.218 ms. Live samples deleted 128 snapshots per transaction before the drain and zero afterward.

A final SQL check found all 2,000 latest labels from the write phase, 2,000 anchors strictly older than the cutoff, zero ownership layouts with multiple anchors at or before the cutoff, and zero orphan payloads.

| Operation | EXPLAIN plan | Actual rows reported by ANALYZE |
| --- | --- | --- |
| `listPlayers` | `player_time` range with index grouping for distinct UUIDs, latest lookup by `player_time`, primary-key join, temporary table and filesort | Both pages derived 2,000 players, ran 4,000 latest index probes returning one row each, and joined 2,000 snapshot rows. The offsets have similar cost because MariaDB resolves and sorts the latest labels before returning either page. |
| `listLayouts` | `player_stream` covering scan for grouped IDs, then primary-key joins | 4,260 / 4,260 / 4,231 index rows and three snapshot rows |
| `listInLayouts` | `player_time` range in descending chronological order, applying the stream filter | 31 rows on first pages and 3,631 on deep pages in all phases |
| `cleanBefore` expiry | `capture_time` range with `player_stream` FirstMatch for the later snapshot | 128 outer rows and 256 inner rows during the backlog. After the drain, 2,000 outer rows and about 21,400 inner rows confirmed that the remaining older rows were anchors. |
| `cleanBefore` deletes | Primary-key range for a snapshot. Full payload scan with a dependent indexed `payload_hash` reference check. | One row per snapshot delete. The payload scan read 5,000 / 5,000 / 4,000 rows and made one indexed probe per row. |

The post-prune spot check also called the production Java methods, including JDBC and the shared capture queue. Across 15 warm samples, first/deep player pages took 9.213 / 9.051 ms median, layouts took 1.287 ms, first/deep snapshot pages took 0.554 / 4.138 ms, and cleanup took 14.757 ms. With cleanup, one capture, and a deep player page submitted in that order, the capture completed in 16.968 ms median (20.208 ms maximum), and the page in 26.030 ms median (29.891 ms maximum).

This check used 50 ms as a warm local reference for one operation or the measured short queue, based on a 20 TPS tick interval. The worker is asynchronous, so these measurements represent queue occupancy and response time. The first cleanup transaction exceeded that reference. Player-count scaling, remote database latency, and sustained concurrent traffic were unmeasured. `MariaDbInventoryHistoryTest` covers latest labels, timestamp and ID ties, layout filtering, retention anchors, bounded batches, and shared-payload cleanup.

The later query that hides historical duplicate snapshots uses `LAG` to compare each snapshot with the previous snapshot in the same ownership layout before applying the page limit. On the initial fixture above, the first page took 6.596 ms and the page at offset 2,400 took 6.740 ms, each the median of three warm server-side samples.
