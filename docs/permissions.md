# InventoryNexus permissions

The commands below use `/inventorynexus`. The `/in` and `/mvinv` aliases use the same permission checks when available. On Paper with standard Bukkit defaults, operators have the command permissions. Bypass permissions require an explicit grant even for operators. A permissions manager can override those defaults.

## Permission bundles

| Permission | Default grant | What it includes |
| --- | --- | --- |
| `inventorynexus.default` | Explicit grant | Help, world and group information, the world group list, and `/inventorynexus lastlocation` for personal travel to another world. |
| `inventorynexus.admin` | Server operators | Everything in `inventorynexus.default` and all other InventoryNexus commands, including inventory viewing and editing, history, storage, group management, and bulk edits. |

Grant `inventorynexus.default` to groups that should have cross-world last-location travel. For a group that only needs help and group information, grant `inventorynexus.help`, `inventorynexus.info`, and `inventorynexus.list` individually. Inventory separation bypasses and Multiverse-Core teleport permissions are separate grants for both bundles.

For LuckPerms groups named `default` and `admin`, use the commands below. Substitute your own group names as needed. [LuckPerms permission commands](https://github.com/LuckPerms/wiki/blob/master/pages/Permission-Commands.md)

```text
/lp group default permission set inventorynexus.default true
/lp group admin permission set inventorynexus.admin true
```

## Commands and diagnostics

| Permission | Commands | What the grant allows |
| --- | --- | --- |
| `inventorynexus.help` | `/inventorynexus help` | Open command help. |
| `inventorynexus.info` | `/inventorynexus info <world-or-group>` | Inspect a world's or group's membership and shares. |
| `inventorynexus.list` | `/inventorynexus list` | List configured world groups. |
| `inventorynexus.config` | `/inventorynexus config <name> [value]`, `/inventorynexus storage` | Read or change properties exposed by the config command. Check the active storage backend and pending writes. |
| `inventorynexus.storage.reset` | `/inventorynexus admin` → **Seasonal Reset**, `/inventorynexus storage reset` | Schedule a reset of InventoryNexus MariaDB data at the next full restart, with optional advancement clearing. Before restarting, stop the server and preserve matching native player data, plugin data, and scoped MariaDB tables. See the [seasonal reset runbook](migration.md#seasonal-reset). |
| `inventorynexus.reload` | `/inventorynexus reload` | Reload InventoryNexus configuration and group definitions. |
| `inventorynexus.debug` | `/inventorynexus integrations` | See the status of the optional integrations. |
| `inventorynexus.cache.stats` | `/inventorynexus cache stats` | Inspect profile cache statistics. |
| `inventorynexus.cache.invalidate` | `/inventorynexus cache invalidate all`, `/inventorynexus cache invalidate player <player>` | Evict all profile caches or the selected player's cached world and group profiles. |

Each command checks its permission before queuing an action. The sender who queued it can use `/inventorynexus confirm <code>` within 30 seconds.

## Inventories and locations

| Permission | Commands | What the grant allows |
| --- | --- | --- |
| Any of `inventorynexus.history`, `inventorynexus.view`, `inventorynexus.view.modify`, or `inventorynexus.storage.reset` | `/inventorynexus admin` | Open the in-game admin menu. Each branch checks its own permission. Current Inventory is read-only with `inventorynexus.view` and editable with `inventorynexus.view.modify`. |
| `inventorynexus.view` | `/inventorynexus view <player> <world>` | Open a read-only view of an online or offline player's inventory for a world. |
| `inventorynexus.view.modify` | `/inventorynexus modify <player> <world>` | Open the inventory editor for a player and world. This command checks `inventorynexus.view.modify` directly. Grant `inventorynexus.view` as well for access to `/inventorynexus view`. |
| `inventorynexus.give` | `/inventorynexus give` | Add an item to a player's live or stored inventory for the selected world and profile. |
| `inventorynexus.lastlocation` | `/inventorynexus lastlocation <world>`, `/inventorynexus ll <world>` | Teleport yourself to your saved location in another world or to its spawn when no saved location applies. Selecting your current world leaves you where you are. |
| `inventorynexus.history` | `/inventorynexus history`, `history status`, `list`, `show`, `inspect`, `compare`, `capture` | Browse and preview anyone's snapshots in-game, compare snapshots or a live inventory, check history status, and capture snapshots of online players. MariaDB and `history.enabled: true` are required for capture and lookup. |
| Both `inventorynexus.history` and `inventorynexus.view.modify` | **Restore Inventory** in a snapshot preview | Confirm a live restore of captured inventory, armor and off-hand slots for the same player and profile owners. |

## World groups and sharing

| Permission | Commands | What the grant allows |
| --- | --- | --- |
| `inventorynexus.group` | `/inventorynexus group` | Open the interactive group prompts. This single grant permits creating, editing, and deleting groups through the prompts. |
| `inventorynexus.creategroup` | `/inventorynexus create-group` | Create a group and optionally give it initial worlds and shares. |
| `inventorynexus.deletegroup` | `/inventorynexus delete-group` | Delete a group. |
| `inventorynexus.addworlds` | `/inventorynexus add-worlds` | Add worlds to a group. |
| `inventorynexus.removeworlds` | `/inventorynexus remove-worlds` | Remove worlds from a group. |
| `inventorynexus.addshares` | `/inventorynexus add-shares`, `/inventorynexus toggle` | Add shares to a group or toggle a server-wide optional share. |
| `inventorynexus.removeshares` | `/inventorynexus remove-shares` | Remove shares from a group. |
| `inventorynexus.adddisabledshares` | `/inventorynexus add-disabled-shares` | Add shares to a group's disabled-share list. |
| `inventorynexus.removedisabledshares` | `/inventorynexus remove-disabled-shares` | Remove shares from a group's disabled-share list. |
| `inventorynexus.checkgroupconflict` | `/inventorynexus check-group-conflicts` | Report overlapping groups that handle the same shares. |

## Import and bulk edits

| Permission | Commands | What the grant allows |
| --- | --- | --- |
| `inventorynexus.migrate` | `/inventorynexus migrate <source>` | Run an enabled, registered InventoryNexus importer after confirmation. The JAR ships without an importer. Tab completion lists enabled sources. |
| `inventorynexus.importplayerdata` | `/inventorynexus playerdata import <world>` | Show availability and upstream Multiverse-Inventories information for vanilla player-data import. See the [migration guide](migration.md#importing-from-legacy-inventory-plugins). |
| `inventorynexus.bulkedit` | `/inventorynexus bulkedit …` | Run any of the inventory and profile maintenance commands below. This grant includes operations that can clear or overwrite stored inventories. |

| Subcommand after `/inventorynexus bulkedit` | What it does |
| --- | --- |
| `globalprofile clear` | Delete selected players' global metadata, with an option to clear their scoped profiles as well. |
| `globalprofile modify` | Change a global profile property such as `last-world` or `load-on-login`. |
| `playerprofile clear` | Delete stored profiles in selected world or group scopes and profile types. |
| `playerprofile clone-player` | Copy one player's scoped profiles to another player. |
| `playerprofile clone-world-group` | Copy player profiles between world or group scopes. |
| `playerprofile delete` | Remove selected shares from stored profiles. |
| `migrate inventory-serialization nbt` | Rewrite stored inventory data using Paper's item-byte serialization. |
| `migrate inventory-serialization bukkit` | Rewrite stored inventory data using Bukkit's serialization. |
| `migrate player-name` | Move player-named JSON profiles after a username change. |

## Bypassing inventory separation

Set `share-handling.enable-bypass-permissions: true` in `plugins/InventoryNexus/config.yml` to enable these checks. Use the actual world or group name for a scoped grant. Game-mode grants use `inventorynexus.bypass.gamemode.<mode>` with the lowercase mode name.

| Permission | When it applies |
| --- | --- |
| `inventorynexus.bypass.world.<world>` | Skip the incoming profile switch when **leaving** that world, or when changing game mode **inside** it. |
| `inventorynexus.bypass.world.*` | Apply the world bypass to every world. |
| `inventorynexus.bypass.group.<group>` | Skip loading that destination group's profile on a cross-world transition. Shares without a group providing them can still be loaded from the destination world's profile. |
| `inventorynexus.bypass.group.*` | Apply the destination-group bypass to every group. |
| `inventorynexus.bypass.gamemode.survival` | Skip the profile switch when changing into Survival. |
| `inventorynexus.bypass.gamemode.creative` | Skip the profile switch when changing into Creative. |
| `inventorynexus.bypass.gamemode.adventure` | Skip the profile switch when changing into Adventure. |
| `inventorynexus.bypass.gamemode.spectator` | Skip the profile switch when changing into Spectator. |
| `inventorynexus.bypass.gamemode.*` | Skip profile switches into every game mode during a mode-only change. |
| `inventorynexus.bypass.*` | Grants the world and group wildcard children in Bukkit. Its world bypass also covers mode switches inside those worlds. |

The group check runs on cross-world reads. Login, logout, and mode-only handling use their own profile rules. When `performance.always-write-world-profile` is enabled, a world or game-mode bypass can still save the outgoing world profile. The bypass controls which inventory data is applied. The underlying teleport or mode change proceeds under the permissions of the command or plugin that performs it.

Universal wildcard grants such as `inventorynexus.*` depend on the permissions manager. With the LuckPerms integration enabled, `mvinv:worldgroup=<group>` is available as a context for the player's current world group.

## Multiverse's `ll:` destination

When the optional Multiverse-Core integration registers `ll:`, Core applies its own teleport permissions. The adapter uses `ll` as the destination type and the loaded world's name as the finer suffix. [Multiverse teleport permission rules](https://mvplugins.org/core/fundamentals/commands-usage/)

| Multiverse permission | What it allows |
| --- | --- |
| `multiverse.teleport.self.ll` | Use `/mvtp ll:<world>` on yourself. |
| `multiverse.teleport.other.ll` | Use the `ll:` destination to teleport another player. |
| `multiverse.teleport.self.ll.<world>` | Additional per-world grant for self-teleport when Core enables `use-finer-teleport-permissions`. |
| `multiverse.teleport.other.ll.<world>` | Additional per-world grant for teleporting another player when finer permissions are enabled. |
| `multiverse.access.<world>` | Destination world access when Core enables `enforce-access`. |
| `mv.bypass.gamemode.<world>` | Bypass Core's forced game mode for that world. InventoryNexus applies its inventory-sharing rules to the resulting game mode. |

## Legacy registrations

InventoryNexus still registers these legacy nodes. The current command registry leaves them unused.

| Permission | Legacy purpose |
| --- | --- |
| `inventorynexus.import` | Former import permission. The current import and migration entry points use `inventorynexus.importplayerdata` and `inventorynexus.migrate`. |
| `inventorynexus.spawn.self` | Former permission for teleporting yourself to a group spawn. |
| `inventorynexus.spawn.other` | Former permission for teleporting another player to a group spawn. |

See [permission migration](migration.md#compatibility) for older namespaces and aliases.
