# WardenWorks Anti-ESP for older Fabric versions

Same mod as [`fabric/`](../fabric) (1.21.11), built for Minecraft 1.21 to 1.21.10.

## Jars

| Jar (in `versions/<group>/build/libs/`) | MC versions | Tested in-game |
|---|---|---|
| `wardenworks-anti-esp-0.1.1+mc1.21-1.21.1.jar` | 1.21, 1.21.1 | no |
| `wardenworks-anti-esp-0.1.1+mc1.21.2-1.21.3.jar` | 1.21.2, 1.21.3 | no |
| `wardenworks-anti-esp-0.1.1+mc1.21.4.jar` | 1.21.4 | no |
| `wardenworks-anti-esp-0.1.1+mc1.21.5.jar` | 1.21.5 | no |
| `wardenworks-anti-esp-0.1.1+mc1.21.6-1.21.8.jar` | 1.21.6, 1.21.7, 1.21.8 | no |
| `wardenworks-anti-esp-0.1.1+mc1.21.9-1.21.10.jar` | 1.21.9, 1.21.10 | no (one early dev run of the arena self test on 1.21.10 passed 84/84) |

None of these have been run on a real server yet. They compile, and the mixin targets were checked by hand
against each version's classes, but that's it. Run the self tests before calling any of them done.

## Build

```
./gradlew --no-daemon build                 # every group, one after the other
./gradlew --no-daemon -Pmc=1.21.4 build     # just one group (much faster)
```

## How it's laid out

- `src/` is the only source folder. Lines that differ between versions are wrapped in `//#if MC >= 1.21.5` /
  `//#else` / `//#endif`. Each group copies `src/` into its `build/pre/` with the other branches blanked out and
  builds that (the `Preprocess` task in `build.gradle`). Line numbers stay the same, so stack traces match `src/`.
- `Compat.java` holds the calls that are spelled differently between versions (world height, solid blocks,
  `ServerPlayer.level()`, section copies).
- `versions/<group>/gradle.properties` has the Minecraft version, the range in `fabric.mod.json`, the Fabric API
  version and the permissions API version for that group.

## Calls I made

- Groups follow the hotfix pairs (1.21/1.21.1, 1.21.2/1.21.3, 1.21.6-1.21.8, 1.21.9/1.21.10). Each jar is built
  against the newest version in its range. Not tested on the older one in each range yet.
- No 1.20.x builds (dropped on request).
- The locator bar part (waypoint mixins) is only in the 1.21.6+ jars, since the locator bar doesn't exist before that.
- Before 1.21.5, sounds only know the player who made them, not any entity, so blurring the sound of a hidden mob
  relies on the "near a hidden entity" check instead.
- fabric-permissions-api: 0.3.3 up to 1.21.5, 0.4.1 for 1.21.6-1.21.8, 0.5.0 for 1.21.9-1.21.10 (bundled in the jar).
- Mixins are remapped straight into the jar (`useLegacyMixinAp = false`) instead of with a refmap.
- Loom 1.17.21, Mojang mappings, Java 21 for every group.

## Self tests (not run)

The spy self test from the main mod is in `src/selftest/`. It compiles for 1.21.4 and up; it hasn't been ported for
1.21.1 and 1.21.3. Each group has `runSelftest` / `runRealworld` (dev server) and `prodArena_<v>` /
`prodRealworld_<v>` (the built jar on a real Fabric server of each version in the range). Ports: 1.21.1 25637/25638,
1.21.3 25639/25640, 1.21.4 25641/25642, 1.21.5 25643/25644, 1.21.8 25645/25646, 1.21.10 25647/25648.
