# Migrating to InventoryNexus

InventoryNexus runs on Paper with its own commands and profile storage. Multiverse-Core is optional for `ll:` destinations and destination world game-mode coordination. Install or replace the JAR with the server stopped and retain a coordinated backup of the plugin data, profile backend and Minecraft player data.

## From the PlayerNexus development build

1. Stop the server and back up its player data. Copy `plugins/PlayerNexus` to `plugins/InventoryNexus`, keeping the original as a rollback copy. If both folders already contain data, verify which copy to use before replacing anything.
2. Move the old plugin JAR out of `plugins` and install the InventoryNexus JAR. Startup stops if the old JAR is loaded, or if it finds old plugin data and the InventoryNexus configuration is missing.
3. Update scripts from `/playernexus` and `/pn` to `/inventorynexus` and `/in`. Move permission grants and explicit denies from `playernexus.*` to `inventorynexus.*`. Rename any custom `playernexus_<locale>.properties` files to `inventorynexus_<locale>.properties` in the copied folder. Plugins declaring `depend: [PlayerNexus]` should use `InventoryNexus`.

## From Multiverse-Inventories

Validate on a disposable Paper server with a backup of the original plugin data and corresponding world player data. Close the old server before making the copy so the plugin and Minecraft finish writing current profiles.

1. Copy the complete `plugins/Multiverse-Inventories` folder to `plugins/InventoryNexus`. Keep both the original folder and the backup. Copy `config.yml`, `groups.yml`, the `worlds`, `groups` and `players` directories, and any player name mapping or locale files present.
2. Remove the Multiverse-Inventories JAR from the staging server and install the InventoryNexus JAR. InventoryNexus refuses to enable alongside a loaded Multiverse-Inventories plugin or when it detects a legacy data folder and the InventoryNexus configuration is missing.
3. Keep the same game-mode and share settings for the first validation pass. Compare configured groups and check several known players' inventories and last locations, including the hub, dimensions, and the Java and Bedrock UUIDs your server already uses.
4. Update permission grants and scripts. Verify /inventorynexus help, group, reload, and relevant inventory commands before using them during a cutover.
5. For a rollback, stop InventoryNexus, remove its JAR and restore the original plugin JAR, plugin data and corresponding world player data from the same checkpoint.

## Compatibility

- JSON profile paths, mode keys, UUID-based global profiles, serialized location aliases and Paper inventory bytes keep their existing representation.
- Upgrading an existing InventoryNexus installation requires a JAR replacement and a full server restart. Keep the existing `plugins/InventoryNexus` folder and configuration.
- Commands are available under `/inventorynexus`, `/in` and `/mvinv`. Move standalone aliases such as `/mvinvinfo` and `/mvinvreload` to subcommands of `/inventorynexus`. Queued commands now require InventoryNexus's own confirmation, including for console.
- Move command permission grants from `multiverse.inventories.<node>` to `inventorynexus.<node>`. Move bypass grants from `mvinv.bypass.<scope>` to `inventorynexus.bypass.<scope>`. Preserve explicit denies and LuckPerms contexts when copying permissions. See the [permission reference](permissions.md) for current command requirements.
- The existing LuckPerms world-group context and PlaceholderAPI expansion identifiers are retained. Rename custom locale files from `multiverse-inventories_<locale>.properties` to `inventorynexus_<locale>.properties`.
- Third-party plugins with `depend: [Multiverse-Inventories]` need to change that declaration to `InventoryNexus` and rebuild against the current API. The existing inventory API and event package names are retained where practical. The service locator, configuration implementation and formerly Core-provided library types changed, so test any plugin compiled against those signatures. InventoryNexus does not advertise the upstream plugin name to Bukkit's dependency resolver.
- Vanilla and third-party Bukkit world changes drive the same inventory transition handlers with or without Multiverse. The optional adapter supplies Core's last-location destination. Multiverse administrative reloads and debug dumps do not control InventoryNexus.

## Importing from legacy inventory plugins

`/inventorynexus migrate <source>` uses enabled providers registered through `MultiverseInventoriesApi.getDataImportManager().register(...)`. InventoryNexus ships without a concrete importer. Installing MultiInv, WorldInventories or PerWorldInventory alone does not register one. Use tab completion to see enabled sources. A compatible provider can register its own source name. Take a backup before confirming an import because it can overwrite existing profiles.

The vanilla `playerdata import` entry point reports availability only. Its links describe the upstream Multiverse-Inventories importer, whose InventoryNexus compatibility remains unverified.

## Storage and recovery

JSON is the default. Both backends accept outgoing transition snapshots into a local journal before the destination inventory is applied. Publication to JSON files or MariaDB can finish later. Keep the journal with the plugin data. Startup replays pending writes before reopening player admission. A failed replay or other startup failure that puts existing profile data at risk closes player admission.

Make storage and history changes in `plugins/InventoryNexus/config.yml` while stopped and use a full restart. For recovery, preserve the current files and database before restoring a coordinated checkpoint. For JSON, keep the profile files, name index and `json-journal/` together. Replay pending journals with the current build before downgrading.

### Testing MariaDB storage

Use a stopped staging copy of the server, including its InventoryNexus folder and world player data. Create a dedicated, empty MariaDB database and give the test account access to create and update tables in that database. Edit the `storage` section of `plugins/InventoryNexus/config.yml`.

```yaml
storage:
  type: mariadb
  mariadb:
    host: localhost
    port: 3306
    database: inventorynexus_test
    username: inventorynexus_test
    password: '${INVENTORYNEXUS_DB_PASSWORD}'
    table-prefix: in_
    verify-tls: true
```

Set `INVENTORYNEXUS_DB_PASSWORD` in the server process environment or replace the placeholder with the quoted password. For a disposable database bound to loopback without TLS, set `verify-tls: false`. The connector is downloaded separately on first use. For offline setup, place the official `mariadb-java-client-4.0.0.jar` in `plugins/InventoryNexus/lib/` before starting. InventoryNexus verifies its checksum. [MariaDB Connector/J 4.0.0](https://central.sonatype.com/artifact/org.mariadb.jdbc/mariadb-java-client/4.0.0)

For a dedicated database, set `table-prefix: ''` to create unprefixed tables. Choose the prefix before initializing or importing the database and keep that setting when reopening it.

Start the server and look for `Verified MariaDB cutover` and `Profile storage: MariaDB` in the log. On the first startup, InventoryNexus creates an empty store or imports the existing JSON profiles. Subsequent startups verify the database against the installation marker. Import verifies the destination records against the source and refuses unresolved UUIDs or an occupied destination. `/inventorynexus storage` shows the active backend and pending writes. Changing storage settings requires a full restart.

On first startup with the new JAR, an existing schema 1 installation automatically acquires its writer lock, creates a verified archive in `plugins/InventoryNexus/mariadb-backups/`, and upgrades to schema 2 before admitting players. The archive includes a SQL export of the InventoryNexus tables, installation marker files, and pending journal entries. If the configured account lacks a required grant, the log identifies the exact table and privilege to request from the host. For recovery, restore `database.sql` into an empty database and use the archive's installation markers in a matching plugin data folder. Place archived journal entries in `mariadb-journal/<installation UUID>/`, under the additional generation UUID subfolder if the archive includes a seasonal generation marker. Use the corresponding Minecraft player data when recovering a previous season.

#### Seasonal reset

Choose **Seasonal Reset** in `/inventorynexus admin`, select **Keep Advancements** or **Clear Advancements**, then review the selection and click **Schedule Seasonal Reset**. From the console, run `/inventorynexus storage reset` to keep advancements or `/inventorynexus storage reset --clear-advancements` to clear them, then confirm the request.

At the next full restart, InventoryNexus backs up its MariaDB tables and pending writes, clears its profiles, player name index, saved locations, and history in one transaction, and starts a new journal. With **Clear Advancements** selected, it archives and clears native advancement progress for every player, including players who are offline. On each player's first login, it clears the player's carried items, Ender Chest, saved respawn point and survival stats, including health, XP, hunger and potion effects. It loads the new season profile and places the player at the spawn of the world they joined. The reset preserves world terrain and unrelated database tables.

The verified pre-reset database archive is `mariadb-backups/before-seasonal-reset-<installation UUID>-<request UUID>.zip`. When cleared, native advancements are archived in `advancements-before-seasonal-reset-<request UUID>` beside the active advancement directory, under `<world>/players` on Paper 26 or `<world>` on older versions. The second line of `mariadb-seasonal-reset.pending` is the request UUID, which becomes the new seasonal generation. If startup is interrupted, leave the pending marker, generation marker, archives, and journals in place and restart with players disconnected. If the new generation is already published, startup clears the pending marker and opens that generation.

To restore the previous season, import `database.sql` from that archive into an empty schema. Use the archive's `mariadb-active.id` and, when present, its `mariadb-seasonal-generation.id` in a matching plugin data folder. Place the files from `journal/` in `mariadb-journal/<installation UUID>/` or its archived generation subfolder, and use the corresponding Minecraft player data and, if advancements were cleared, the advancement archive. If an older build interrupted a reset before publishing its generation, use the archived SQL rows and generation to identify and restore the previous season before scheduling a fresh reset.

Join with a known player, switch between Survival and Creative, cross an inventory boundary, then stop and restart the server. Check that both inventories and the last location are restored. If database startup fails, logins stay closed. Pending writes are replayed before logins reopen. Keep the `mariadb-active.id` and `mariadb-journal` files with the server data. To test rollback to JSON, restore the matching pre-cutover server backup.

## Adopting game-mode sharing on existing profiles

With game-mode handling disabled, the default profile is already stored under `SURVIVAL`. A shared sharable continues to use that value after mode separation is enabled. Existing Creative, Adventure and Spectator values for other sharables stay in their respective entries. An unvisited mode can start with an empty inventory.

When switching a previously isolated sharable to shared, the `SURVIVAL` value becomes authoritative for that world or group. The other modes' historical values stay in the backend. If a different mode contains the value you want to keep, back up the data, choose and review that value on a staging copy, and transfer that one sharable into the scope's `SURVIVAL` entry before enabling the rule. Changing the rule back to isolated can expose the earlier per-mode values, so validate the rollback with the same care.

InventoryNexus rejects reloads, group edits, and config commands that would change a connected player's inventory, armor, offhand, or ender chest owner. Have affected players disconnect under the old policy and let their profile saves finish before retrying. If a save was cancelled or failed, resolve the problem and have the player reconnect and quit under the old policy. Edits that keep the same owners can take effect while players are online. Fix the reported field before retrying a rejected reload. The live settings and group assignments stay in effect after rejection.

Apply this update with the existing policy and let players join and quit normally before scheduling an ownership cutover. That records the inventory owners alongside their Minecraft player data. On reconnect after a policy change, InventoryNexus can save the carried items to their previous owner before loading the new profile. Players whose data predates this update need a session under the old policy to record those owners. For a planned cutover, keep a coordinated backup of the plugin data, backend, and Minecraft player data.
