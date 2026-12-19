# World Height Limit

**Increase Minecraft's build height with an automatically generated datapack.** World Height Limit raises the top of the world (default **Y=2031**) and lets server owners control who can build above the normal vanilla height limit.

The project includes **one universal server plugin JAR** for **Bukkit, Spigot, Paper, Purpur, and Folia (1.17–26.3)**, plus **Fabric** and **NeoForge** mods for singleplayer worlds and dedicated servers.

## Supported Minecraft versions

| Platform | Version ranges | Notes |
| --- | --- | --- |
| Bukkit / Spigot / Paper / Purpur / Folia | 1.17–26.3 | Single universal JAR (Folia requires 1.19+) |
| Fabric | 1.19.x, 1.20–1.20.4, 1.20.5–1.20.6, 1.21–1.21.11 | Requires Fabric API |
| NeoForge | 1.20.2–1.20.4, 1.20.5–1.20.6, 1.21–1.21.11 | Standalone mod |

## What it does

- Generates a datapack in the world save using the format required by that Minecraft version (1.17 through 26.3).
- Lets you configure a global or per-dimension target height for the Overworld, Nether, and End, and removes disabled dimension files on reload.
- Aligns generated datapack heights to Minecraft's 16-block sections and enforces configured build limits cleanly.
- Protects against accidental height lowering with `/worldheightlimit set [scope] <maxY> confirm`.

### Server plugin features

- Permission-based building above the vanilla limit (`highbuildlimit.bypass`) plus tiered group limits (`worldheightlimit.limit.<Y>`, e.g. `worldheightlimit.limit.512`).
- Separate controls for block placing (including doors and beds), block breaking, buckets, pistons, dispensers, and plant/tree growth.
- Optional per-world overrides (`world-overrides`) for custom worlds.
- Configurable permissions, denial messages, and notification modes (`CHAT`, `ACTION_BAR`, `TITLE`, `BOTH`, `OFF`).
- Safe non-destructive `/worldheightlimit relight [radius|all|<world>]` command on Paper/Purpur `1.21+` to recalculate lighting for **currently loaded chunks only** (including `all` — unloaded chunks are skipped) without losing blocks.
- Diagnostics via `/worldheightlimit debug` comparing the actual loaded world height and lighting attributes against the generated datapack.

### Fabric and NeoForge features

- World height expansion for singleplayer worlds and dedicated servers (`config/world-height-limit.json`).
- Configurable build restrictions above the vanilla height limit on multiplayer servers (singleplayer host and operators bypass automatically; Fabric also supports LuckPerms / Fabric Permissions API).
- Full `/worldheightlimit` command set for status, debug, worlds, config, reload, and changing target height per dimension.

## Commands and permissions

Primary command: `/worldheightlimit` (aliases: `/highbuildlimit`, `/whl`).

| Command | Permission | Purpose |
| --- | --- | --- |
| `/whl help` | - | Show available commands |
| `/whl status` | `highbuildlimit.status` | Show active height and restriction settings |
| `/whl debug [world]` | `highbuildlimit.status` | Compare loaded world height and lighting against generated datapack |
| `/whl worlds` | `highbuildlimit.status` | List loaded worlds and their height ranges |
| `/whl set [all\|overworld\|nether\|end] <maxY> [confirm]` | `highbuildlimit.set` | Change target height (requires `confirm` when lowering) |
| `/whl relight [radius\|all\|<world>]` | `highbuildlimit.relight` | Safely recalculate lighting for **currently loaded chunks only** (`all` = loaded chunks across loaded worlds; server plugin) |
| `/whl reload` | `highbuildlimit.reload` | Reload config and sync datapack files |

Build permissions (server plugin):
- `highbuildlimit.bypass` - build up to the configured `target-max-y`.
- `worldheightlimit.limit.<Y>` - allow building up to `Y`.

## Installation and important notes

1. **Back up your world** before changing its height.
2. Put the server plugin JAR in `plugins/`, or install the matching Fabric/NeoForge JAR in `mods/`.
3. Start the server or world once to generate the datapack, then **fully stop and start it again** so Minecraft loads the new world height.

A full restart is also required after changing the target height. Keep the generated datapack installed if you have built above the vanilla limit. Stable vanilla datapacks support heights up to **Y=2031**.

## Server statistics

The server plugin uses bStats for anonymous usage statistics: [view World Height Limit on bStats](https://bstats.org/plugin/bukkit/World%20Height%20Limit/34825). Server owners can disable reporting in `plugins/bStats/config.yml` or by setting `metrics.bstats-plugin-id: 0`.

[Source code on GitHub](https://github.com/SORFIN-apple/world-height-limit-plugin)
