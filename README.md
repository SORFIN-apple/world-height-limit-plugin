# World Height Limit

Source repository for World Height Limit, a Minecraft plugin and mod that raises the vertical build limit by generating a version-aware datapack in the world save folder, with optional build restrictions above the normal vanilla height limit.

- **Server plugin**: one universal JAR for Bukkit, Spigot, Paper, Purpur, and Folia (Minecraft `1.17` through `26.3`; Folia requires `1.19+`).
- **Fabric and NeoForge mods**: singleplayer and dedicated server builds sharing the same core datapack engine.

## What it does

- Raises the build height to `Y=2031` by default, configurable globally or per dimension (Overworld, Nether, End).
- Detects the Minecraft version and generates the matching `pack.mcmeta` and `dimension_type` JSON schema (`1.17` through `26.3`, including `default_clock` and `has_ender_dragon_fight` on `26.x`).
- Removes disabled dimension JSON files from the datapack on reload.
- Enforces configurable restrictions above the vanilla height limit:
  - Separate toggles for block place (including multi-block items like doors and beds), block break, buckets, pistons, dispensers, and plant/tree growth.
  - Full bypass (`highbuildlimit.bypass`), tiered height permissions (`worldheightlimit.limit.<Y>`), and per-world overrides (`world-overrides`).
  - Build restriction enforcement on Fabric (with optional Fabric Permissions API / LuckPerms support) and NeoForge.
- In-game `/worldheightlimit set [all|overworld|nether|end] <maxY> [confirm]` with lowering protection across all platforms.
- Tab completion, relative `~` coordinates, BlockState support, and Folia-safe `/fill` and `/platform` admin commands.
- `/worldheightlimit debug` compares the actual loaded world height against the generated datapack.

## Supported versions

| Platform | Minecraft versions | Release file |
| --- | --- | --- |
| Bukkit / Spigot / Paper / Purpur / Folia | `1.17` - `26.3` | `WorldHeightLimit-v2.0.0-Server-1.17-26.3.jar` |
| Fabric | `1.19.x`, `1.20-1.20.4`, `1.20.5-1.20.6`, `1.21-1.21.11` | `WorldHeightLimit-v2.0.0-Fabric-<range>.jar` |
| NeoForge | `1.20.2-1.20.4`, `1.20.5-1.20.6`, `1.21-1.21.11` | `WorldHeightLimit-v2.0.0-NeoForge-<range>.jar` |

Minecraft `1.16.x` is not supported by this datapack-based approach.

## Commands and permissions

Primary command: `/worldheightlimit` (aliases: `/highbuildlimit`, `/whl`).

| Command | Server permission | Purpose |
| --- | --- | --- |
| `/whl status` | `highbuildlimit.status` | Show current height and restriction settings |
| `/whl debug` | `highbuildlimit.status` | Compare loaded world height against generated datapack |
| `/whl worlds` | `highbuildlimit.status` | List loaded worlds and their Y ranges |
| `/whl set [all\|overworld\|nether\|end] <maxY> [confirm]` | `highbuildlimit.set` | Change target height (`confirm` required when lowering) |
| `/whl reload` | `highbuildlimit.reload` | Reload config and sync datapack files |
| `/whl fill <x1> <y1> <z1> <x2> <y2> <z2> <block>` | `highbuildlimit.fill` | Fill an area (supports `~` coords and BlockStates; Folia-safe) |
| `/whl platform <radius> <block> [y]` | `highbuildlimit.fill` | Create a square platform around the player |
| `/whl help` | - | Show command help |

Build permissions:
- `highbuildlimit.bypass` - build up to `target-max-y`.
- `worldheightlimit.limit.<Y>` - allow a player or group to build up to `Y` (e.g. `worldheightlimit.limit.512`).

## Repository layout

- `shared/core/` - version detection, dimension validation, datapack JSON generation, and access math.
- `shared/server-metrics/` - bStats bootstrap (`pluginId = 34825`).
- `src/` - universal server plugin source and JUnit 5 tests for `shared/core`.
- `fabric/`, `fabric-1.19.x/`, `fabric-1.20.0-1.20.4/`, `fabric-1.20.5-1.20.6/` - Fabric builds sharing one codebase.
- `neoforge/`, `neoforge-1.20.2-1.20.4/`, `neoforge-1.20.5-1.20.6/` - NeoForge builds sharing one codebase.
- `tools/` - release packaging scripts (`package-release.sh`, `package-server-jars.ps1`) and smoke tests (`tools/height-smoke`).

## Building from source

Requires Java 21 to build (the universal server plugin targets Java 16 bytecode for 1.17+ compatibility).

```bash
# Run unit tests and build the universal server plugin JAR
./gradlew test build

# Build all targets and package release-v2.0.0/ with SHA-256 checksums
./tools/package-release.sh
```

## Safety notes

- Back up your world before changing its height.
- A full server restart (or world reload in singleplayer) is required after the first launch or any datapack height change.
- Removing a height-expanding datapack from a world with blocks above vanilla height can damage or hide those blocks.
- Stable vanilla datapacks support `Y = -2032` to `2031` (total height `<= 4064`).

## License

Apache-2.0. See [`LICENSE`](LICENSE).
