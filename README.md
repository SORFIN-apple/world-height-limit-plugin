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
- Safe non-destructive `/worldheightlimit relight [radius|all|<world>]` on Paper/Purpur `1.21+` to recalculate lighting for **currently loaded chunks only** (including with `all` — unloaded chunks are never force-loaded) without modifying blocks.
- `/worldheightlimit debug [world]` compares the actual loaded world height and loaded `ambient_light_color` against the generated datapack.

## Supported versions

| Platform | Minecraft versions | Release file |
| --- | --- | --- |
| Bukkit / Spigot / Paper / Purpur / Folia | `1.17` - `26.3` | `WorldHeightLimit-v2.0.2-Server-1.17-26.3.jar` |
| Fabric | `1.19.x`, `1.20-1.20.4`, `1.20.5-1.20.6`, `1.21-1.21.11` | `WorldHeightLimit-v2.0.0-Fabric-<range>.jar` |
| NeoForge | `1.20.2-1.20.4`, `1.20.5-1.20.6`, `1.21-1.21.11` | `WorldHeightLimit-v2.0.0-NeoForge-<range>.jar` |

Minecraft `1.16.x` is not supported by this datapack-based approach.

## Commands and permissions

Primary command: `/worldheightlimit` (aliases: `/highbuildlimit`, `/whl`).

| Command | Server permission | Purpose |
| --- | --- | --- |
| `/whl status` | `highbuildlimit.status` | Show current height and restriction settings |
| `/whl debug [world]` | `highbuildlimit.status` | Compare loaded world height and lighting against generated datapack |
| `/whl worlds` | `highbuildlimit.status` | List loaded worlds and their Y ranges |
| `/whl set [all\|overworld\|nether\|end] <maxY> [confirm]` | `highbuildlimit.set` | Change target height (`confirm` required when lowering) |
| `/whl relight [radius\|all\|<world>]` | `highbuildlimit.relight` | Recalculate lighting for **currently loaded chunks only** (`all` = loaded chunks across loaded worlds; Paper/Purpur `1.21+`, zero block loss) |
| `/whl reload` | `highbuildlimit.reload` | Reload config and sync datapack files |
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

# Build all targets and package release-v2.0.2/ with SHA-256 checksums
./tools/package-release.sh
```

## Safety notes

- Back up your world before changing its height.
- A full server restart (or world reload in singleplayer) is required after the first launch or any datapack height change.
- Removing a height-expanding datapack from a world with blocks above vanilla height can damage or hide those blocks.
- Stable vanilla datapacks support `Y = -2032` to `2031` (total height `<= 4064`).
- **Lighting recovery by server engine:**
  - **Paper / Purpur `1.21+` (including `26.3`)**: back up worlds, upgrade to `2.0.2` and perform a full restart so the fixed datapack loads, then run `/whl relight` (or `/paper fixlight 32` in-game) in affected areas. `/whl relight` (including `/whl relight all`) only processes **currently loaded chunks**; move into unloaded affected areas and run it again. **Do not use `--forceUpgrade` on Paper `26.1+` / `26.3`** (Paper disables `--forceUpgrade` and exits on startup).
  - **Older Paper (`1.17` – `1.20.6`)**: run `/paper fixlight` in-game as an operator.
  - **Spigot / Bukkit**: back up all worlds and run your Spigot or Vanilla server JAR once with `--forceUpgrade --eraseCache --nogui` (note: Multiverse worlds are not upgraded automatically).
  - **Folia**: fully restart onto `2.0.2+` first to restore dimension ambient lighting; global chunk relighting is unavailable on Folia, so trigger local light updates or relight a backup on Paper.

## License

Apache-2.0. See [`LICENSE`](LICENSE).
