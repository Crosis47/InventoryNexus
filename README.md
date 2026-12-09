# InventoryNexus

InventoryNexus manages Minecraft player profiles, inventories and other sharables across worlds, world groups and game modes. It derives from [Multiverse-Inventories](https://github.com/Multiverse/Multiverse-Inventories) and runs as an independent plugin. Multiverse-Core is optional.

## Build

Run `./gradlew build` with Java 21. Use `gradlew.bat build` on Windows. The installable artifact is `build/libs/InventoryNexus-0.1.0-SNAPSHOT.jar`. Paper 26.3 requires Java 25 or newer to run.

## Commands and integrations

- `/inventorynexus` or `/in` opens help. The `/mvinv` root is retained for existing scripts.
- `/inventorynexus admin` opens the in-game inventory administration menu. Choose **Snapshot History** or **Current Inventory**, then select a player, a world or group, and a game-mode profile if enabled. Grouped worlds appear under their group. Current Inventory asks which member world to use when the group has several saved worlds with world-specific data. Editing requires `inventorynexus.view.modify`.
- `/inventorynexus lastlocation <world>` resolves a stored location or the loaded world's spawn.
- `/inventorynexus integrations` reports integration status.
- Administrative operations that require confirmation use `/inventorynexus confirm <code>`.
- See the [permission reference](docs/permissions.md) for the `inventorynexus.default` and `inventorynexus.admin` bundles, individual commands, bypasses, and Multiverse teleport permissions.
- Multiverse-Core can register `ll:` destinations. Use `integrations.multiverse.enabled` and `integrations.multiverse.register-last-location-destination` in `config.yml`. Integration changes take effect on restart.

In Current Inventory, click **Ender Chest** to switch to that inventory. In the editor, left-click two slots to move or swap items, or right-click a stack to show its quantity controls. The increase and decrease buttons adjust by one on a left-click or by 16 on a right-click. Open **Creative Catalog**, choose the first letter of a vanilla item, then left-click it for a stack or right-click it for one. In the target inventory, left-click an empty slot or matching stack to place as many as fit, or right-click to place one. **Back**, **Exit**, and closing the editor save changes. **Exit** closes the menu from any page.

## Separate inventories, shared position

Add these keys to `plugins/InventoryNexus/config.yml` and retain the existing entries under `share-handling`.

```yaml
share-handling:
  enable-gamemode-share-handling: true
  gamemode-shares: [last_location]
  active-optional-shares: [last_location]
```

A mode-only switch changes the inventory without moving the player. The normal world and group boundaries still control last-location restoration. A group can set its own `gamemode-shares` in `groups.yml`. Omit the group key to inherit the global list, use `[]` to isolate all managed sharables, or use `[all]` to share all active sharables. Existing share aliases, composites and exclusions such as `[all, "-inventory"]` are supported. See the [migration notes](docs/migration.md) before changing the policy on existing profiles.

## Inventory crash checkpoints

InventoryNexus saves changed live inventories through Minecraft's player-data save path every five minutes by default, matching vanilla's 6,000-tick autosave interval at 20 TPS. It also checkpoints the live inventory around profile changes. The checkpoint includes the player's carried inventory, armor, offhand, and ender chest. It works with either profile backend. [Paper player-data save API](https://jd.papermc.io/paper/1.21.10/org/bukkit/entity/Player.html#saveData())

Set `performance.inventory-checkpoint-interval-seconds` in `plugins/InventoryNexus/config.yml` to change the interval. Set it to `0` to turn off the additional saves. Saves are spread across ticks and wait while an item is on the inventory cursor. A crash can still lose changes since the last completed checkpoint. Minecraft saves player data and world containers independently.

## MariaDB inventory history

Enable history in `plugins/InventoryNexus/config.yml` on a MariaDB-backed server, then restart.

```yaml
history:
  enabled: true
  snapshot-interval-seconds: 30
  retention:
    snapshot-hours: 48
```

InventoryNexus checks for inventory changes during play and on world and game-mode changes, death, disconnect, shutdown, and supported online inventory edits. It saves a snapshot when inventory contents differ from the previous snapshot for the same profile owners. Spectator profiles are hidden in the admin menu, and history skips captures in Spectator mode. Use `history.triggers` to adjust event capture. Setting the periodic interval to `0` keeps the event and manual capture checks.

- Choose **Snapshot History** in `/inventorynexus admin` to browse snapshots. `/inventorynexus history` is a shortcut to the history player list.
- `/inventorynexus history status` shows whether capture is enabled, pending operations, and startup totals.
- `/inventorynexus history capture <online-player>` checks for a change and prints the new snapshot ID when it saves one.
- `/inventorynexus history list <player> [page]` opens the snapshot browser in-game. It accepts a known player name or UUID and shows 20 snapshots per page.
- `/inventorynexus history show <id>` opens a read-only inventory preview. Use **Ender chest** to see that part of the snapshot when it was captured, or **Back to history** to return to the browser.
- `/inventorynexus history inspect <player> <time-or-#id>` opens the same preview by ID or finds the latest snapshot at or before a time. Use an age such as `15m`, an ISO 8601 timestamp such as `2026-12-03T18:00:00Z`, or an ID such as `#42`.
- `/inventorynexus history compare <player> <from> [to|current]` compares two snapshots or compares a snapshot with the online player's current inventory if you omit `to`. The two sides must use the same inventory profile owners. Use two snapshot selectors for an offline player.

In a snapshot preview, choose **Restore Inventory** and then **Confirm Restore** to replace the captured main inventory, armor and off-hand slots of the online player who owns the snapshot. The player must be in a profile with the same owners as the captured slots. A new **Pre Restore** snapshot is saved before any items are replaced, and its ID is reported. Restoration requires both `inventorynexus.history` and `inventorynexus.view.modify`.

The browser lists snapshots under each recorded group and game-mode profile. Individual world entries for grouped worlds appear under their group. Preview details show the owners recorded at capture time. Shared inventory data stored under the Survival profile appears under Survival even when captured in another game mode.

The server console prints the snapshot list and previews as text. Comparisons also use text in-game. They show quantity changes for each exact item variant and identify slot rearrangements when a section's item totals match. Outputs include snapshot IDs, timestamps, and profile owners. Comparisons show inventory differences between two points in time and cannot establish where missing items went.

History commands require `inventorynexus.history`, which defaults to operators. The MariaDB user needs permission to create the history tables on first enable. Retention keeps one checkpoint at or before the cutoff for each player and inventory ownership layout so unchanged inventories remain inspectable.

## Development

JSON is the default for profile storage. The [MariaDB staging setup](docs/migration.md#testing-mariadb-storage) covers configuration, importing an existing copy, and checking the active backend.

Legacy plugin migration through `/inventorynexus migrate <source>` requires a compatible provider registered with InventoryNexus. The JAR includes the registry and command, and tab completion lists enabled providers. See [legacy importer availability](docs/migration.md#importing-from-legacy-inventory-plugins).

The [architecture and dependency audit](docs/architecture.md) describe the existing profile and storage design. The [roadmap](docs/roadmap.md) tracks incremental development and verification.

The [original BSD 3-Clause license](LICENSE.md) applies to the inherited Multiverse-Inventories code. The [Multiverse-Core notice](licenses/Multiverse-Core-BSD-3-Clause.md) covers the retained infrastructure sources. Both notices ship in the plugin JAR.
