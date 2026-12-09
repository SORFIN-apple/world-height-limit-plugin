# World Height Limit 2.0.0

### One server plugin JAR for 1.17 through 26.3

The server plugin is now packaged as a single universal JAR (`WorldHeightLimit-v2.0.0-Server-1.17-26.3.jar`) for Bukkit, Spigot, Paper, Purpur, and Folia (1.19+). You no longer need to pick a separate build for each Minecraft version range.

### Shared core and mod updates

The server plugin, Fabric, and NeoForge now share the same datapack generator and height validation code.

- Fabric and NeoForge builds now support configurable build restrictions above the vanilla height limit on multiplayer servers (the singleplayer host and server operators bypass automatically; Fabric also checks LuckPerms / Fabric Permissions API when installed).
- Fixed NeoForge `neo_version_range` preventing the mod from loading on 1.21–1.21.10 and 1.20.2–1.20.3.
- Fixed `/worldheightlimit config` showing the server file path to non-operators, and fixed Open-to-LAN guests getting singleplayer admin permissions.
- Fixed stale server state not being cleared when stopping a singleplayer world.
- Updated mod license metadata to Apache-2.0 and fixed hardcoded version output in NeoForge.

### New features

- Added `/worldheightlimit set [all|overworld|nether|end] <maxY> [confirm]` to the server plugin (and per-dimension scope support to Fabric and NeoForge), with lowering protection that requires `confirm`.
- Added per-dimension `target-max-y` settings for Overworld, Nether, and End, plus optional `world-overrides` in `config.yml` for custom worlds.
- Added tiered height permissions on servers using `worldheightlimit.limit.<Y>` (for example, `worldheightlimit.limit.512`).
- Added `/whl` alias, tab completion for all server commands, relative `~` coordinates, and BlockState support (such as `oak_stairs[facing=north]`) in `/whl fill` and `/whl platform`.

### Bug fixes

- Fixed `/whl help` and usage messages stripping `<x1>`, `<y1>`, `<block>`, and other placeholders.
- Made `/whl fill` and `/whl platform` chunk-safe on Folia using `RegionScheduler`, and made config reloads thread-safe.
- Disabled dimensions now have their old JSON files removed from the generated datapack on reload.
- Added validation for Minecraft's vertical limits (`min-y >= -2032`, `target-max-y <= 2031`, total height `<= 4064`).
- Older 1.x `config.yml` files now load with defaults for missing sections instead of disabling the plugin on startup.
- Closed build-limit bypasses for multi-block placements (doors, beds, tall plants), pistons, dispensers, and plant/tree growth.
- `/whl debug` now compares the actual loaded world height against the generated datapack and reports `Restart required` until the server has restarted.
- Fixed the denial message when an admin hits `target-max-y`, fixed `cloud_height` being ignored on 1.21.9–1.21.10, fixed `fill` volume integer overflow, and fixed removing the heightmap warning filter on reload/disable.

### Upgrading from 1.x

Existing `config.yml`, `world-height-limit.json`, `/highbuildlimit`, and `highbuildlimit.*` permissions still work. Replace the old JAR with the 2.0.0 JAR, start the server once to update the datapack if needed, and restart fully if any datapack files changed.
