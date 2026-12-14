# WardenWorks Anti-ESP (NeoForge)

NeoForge port of the Fabric mod in [`../fabric`](../fabric). Same features, same config file
(`config/wardenworks-anti-esp.json`). Server-side only: it registers no network channels, so vanilla clients and
NeoForge clients without the mod can join.

Two subprojects, one per Minecraft version, each with its own copy of the code:

| Folder | Minecraft | NeoForge | Jar |
|---|---|---|---|
| `mc1.21.11` | 1.21.11 | 21.11.48 | `mc1.21.11/build/libs/wardenworks-anti-esp-0.1.0+mc1.21.11-neoforge.jar` |
| `mc1.21.1` | 1.21.1 | 21.1.268 | `mc1.21.1/build/libs/wardenworks-anti-esp-0.1.0+mc1.21.1-neoforge.jar` |

## Build

```
./gradlew --no-daemon build
```

ModDevGradle 2.0.150, Mojang mappings, Java 21. The mixins are the Fabric ones, unchanged except where 1.21.1 differs.

## What changed from Fabric

- Commands: `RegisterCommandsEvent`.
- Start, stop, tick and chunk load/unload: NeoForge server events (`ServerStartedEvent`, `ServerTickEvent.Post`, `ChunkEvent`...).
- Permissions: NeoForge PermissionAPI. `wardenworks.antiesp.admin` falls back to op level 3, `wardenworks.antiesp.bypass`
  is off for everyone by default (same as Fabric). LuckPerms for NeoForge plugs into this.
- `bypassPermission` in the config: NeoForge only answers for nodes some mod registered. If you set a name no mod
  registered, it logs a warning and uses `wardenworks.antiesp.bypass`.
- Stats ping says `"software":"neoforge"`.

1.21.1 only:

- No locator bar in 1.21.1 (it came in 1.21.6), so the waypoint mixins are left out.
- Sounds: 1.21.1 only tells us the source when it's a player. Other sounds still get blurred when a hidden entity
  is at the spot.
- Uses JSpecify at compile time only (1.21.1 doesn't ship it).

## Testing

- Unit tests (`./gradlew test`): line-of-sight math and stats, pass on both versions.
- 1.21.11: the spy self-test passed on a dev server before testing was paused: arena 84/84 (port 25611) and real
  world 26/26 (port 25612), the same as Fabric. Reports are in `mc1.21.11/selftest-report-*.txt`.
- 1.21.1: compiles and builds, but hasn't been tested in-game yet. The self-test is ported (`:mc1.21.1:runSelftest`
  on 25613, `:mc1.21.1:runRealworld` on 25614) but wasn't run. Its locator bar checks are skipped, so it has 82 arena checks.
- Neither jar has been started on its own yet. `runJartest` starts a plain server with only the built jar in
  `run-jartest/mods` for that.
- No real client has joined either version yet.

Self-test runs: delete `run-*/config`, `run-*/world` and `run-*/selftest-report.txt` first, then
`./gradlew --no-daemon :mc1.21.11:runSelftest` (or `runRealworld`). Results go to `run-*/selftest-report.txt`.
